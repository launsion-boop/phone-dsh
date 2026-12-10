// SPDX-License-Identifier: MIT
import Foundation
import Observation
import PhoneDSHAgentCore
import PhoneDSHLoopback
import UIKit
import WebKit

/// Isolated progress model so 1..100% WebView progress KVO ticks only redraw
/// the 2pt hairline without invalidating the browser sheet or `WKWebView` wrapper.
@MainActor
@Observable
final class BrowserProgressModel {
    var progress: Double = 0
}

/// Live state for one tab in the built-in Via-style browser.
struct BrowserTabInfo: Identifiable, Equatable {
    let id: String
    var url: String
    var title: String
    var isLoading: Bool
    var canGoBack: Bool
    var canGoForward: Bool
    var desktopMode: Bool
}

/// Active human-in-the-loop request initiated by `browser_handoff`.
struct BrowserHandoffBanner: Identifiable, Equatable {
    let id: String
    let reason: String
    let tabId: String
    var url: String
    var title: String
}

/// Persistent, hidden-by-default native WKWebView browser runtime exposed to the
/// agent harness via `BrowserMCPServer` and to the user via Settings / handoff card.
@MainActor
@Observable
final class AppBrowserController: NSObject, @preconcurrency BrowserDriving {
    static let shared = AppBrowserController()

    private static let mobileUserAgent =
        "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Mobile/15E148 Safari/604.1"
    private static let desktopUserAgent =
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Safari/605.1.15"

    fileprivate final class ManagedTab: NSObject {
        let id: String
        let webView: WKWebView
        var desktopMode: Bool = false
        var titleObserver: NSKeyValueObservation?
        var urlObserver: NSKeyValueObservation?
        var loadingObserver: NSKeyValueObservation?
        var progressObserver: NSKeyValueObservation?
        var backObserver: NSKeyValueObservation?
        var forwardObserver: NSKeyValueObservation?
        var loadWaiters: [CheckedContinuation<Void, Error>] = []

        init(id: String, webView: WKWebView) {
            self.id = id
            self.webView = webView
        }
    }

    private(set) var tabs: [BrowserTabInfo] = []
    private(set) var activeTabId: String = ""
    var isPresented: Bool = false
    /// Tracks whether `BotChatPage` is actively visible so the root shell avoids
    /// duplicating the inline `BrowserHandoffChatCard` rendered in Bot chat.
    var isBotChatActive: Bool = false
    private(set) var activeHandoff: BrowserHandoffBanner?
    private(set) var lastNotice: String?
    /// Floating draggable mini-window (PiP) state: shown automatically after the
    /// agent operates the browser or the user visits a page, with an explicit close button.
    private(set) var isMiniPreviewAvailable: Bool = false
    private(set) var isMiniPreviewDismissed: Bool = false
    private(set) var isAgentOperating: Bool = false
    private(set) var agentActionStatus: String = ""
    private(set) var miniPreviewImage: UIImage?
    private(set) var searchEngine: BrowserSearchEngine = BrowserSearchEngine.fromStoredID(
        UserDefaults.standard.string(forKey: BrowserSearchEngine.storageKey)
    )
    let progressModel = BrowserProgressModel()

    @ObservationIgnored private var managedTabs: [ManagedTab] = []
    @ObservationIgnored private var nextTabSeq = 1
    @ObservationIgnored private var parkingView: UIView?
    @ObservationIgnored private var handoffContinuation: CheckedContinuation<BrowserUserHandoffResult, Never>?
    @ObservationIgnored private var handoffTimeoutTask: Task<Void, Never>?
    @ObservationIgnored private var agentActivityResetTask: Task<Void, Never>?
    @ObservationIgnored private var miniPreviewSnapshotTask: Task<Void, Never>?
    @ObservationIgnored private var lastMiniSnapshotAt: Date = .distantPast

    var shouldShowMiniPreview: Bool {
        !isPresented && !isMiniPreviewDismissed && (isMiniPreviewAvailable || activeHandoff != nil)
    }

    override private init() {
        super.init()
        // Keep `static let shared` initialization strictly side-effect-free:
        // never create a WKWebView or touch UIWindow during `dispatch_once`,
        // or UIKit/SwiftUI layout can re-enter `shared` recursively.
    }

    // MARK: - Public UI Helpers

    var activeTab: BrowserTabInfo? {
        tabs.first { $0.id == activeTabId } ?? tabs.first
    }

    var activeWebView: WKWebView {
        if let tab = managedTab(for: activeTabId) {
            return tab.webView
        }
        return createManagedTab(initialURL: nil, activate: true).webView
    }

    func openBrowserUI() {
        if managedTabs.isEmpty {
            _ = createManagedTab(initialURL: nil, activate: true)
        }
        isPresented = true
    }

    func hideBrowserUI() {
        let hasActivePage = activeTab.map { !$0.url.isEmpty && $0.url != "about:blank" } ?? false
        if hasActivePage {
            isMiniPreviewAvailable = true
            isMiniPreviewDismissed = false
            captureMiniPreviewSnapshot(force: true)
        }
        isPresented = false
        parkAllWebViewsIfDetached()
    }

    func dismissMiniPreview() {
        isMiniPreviewDismissed = true
    }

    private func noteAgentActivity(_ status: String, tab: ManagedTab? = nil) {
        isMiniPreviewAvailable = true
        isMiniPreviewDismissed = false
        isAgentOperating = true
        agentActionStatus = status
        agentActivityResetTask?.cancel()
        agentActivityResetTask = Task { @MainActor [weak self] in
            try? await Task.sleep(for: .seconds(3))
            guard let self, !Task.isCancelled else { return }
            self.isAgentOperating = false
            if self.activeHandoff == nil {
                self.agentActionStatus = ""
            }
        }
        captureMiniPreviewSnapshot(for: tab, force: false)
    }

    fileprivate func captureMiniPreviewSnapshot(for specificTab: ManagedTab? = nil, force: Bool = false) {
        guard let tab = specificTab ?? managedTab(for: activeTabId) else { return }
        let url = tab.webView.url?.absoluteString ?? ""
        guard !url.isEmpty, url != "about:blank" else { return }
        let now = Date()
        if !force, now.timeIntervalSince(lastMiniSnapshotAt) < 0.75 {
            return
        }
        lastMiniSnapshotAt = now
        miniPreviewSnapshotTask?.cancel()
        miniPreviewSnapshotTask = Task { @MainActor [weak self] in
            guard let self else { return }
            if !self.isPresented { self.parkWebView(tab.webView) }
            let config = WKSnapshotConfiguration()
            config.snapshotWidth = 300
            config.afterScreenUpdates = true
            let bounds = tab.webView.bounds
            if bounds.width > 0, bounds.height > 0 {
                // Capture from top of the viewport (y = 0) with contentInsetAdjustmentBehavior = .never
                // so the window's top safe-area never inserts a blank white band into the PiP preview.
                let captureHeight = min(bounds.height, bounds.width * 1.15)
                config.rect = CGRect(x: 0, y: 0, width: bounds.width, height: captureHeight)
            }
            tab.webView.takeSnapshot(with: config) { [weak self] image, _ in
                guard let self, let image else { return }
                Task { @MainActor in
                    self.miniPreviewImage = image
                }
            }
        }
    }

    func setSearchEngine(_ engine: BrowserSearchEngine) {
        searchEngine = engine
        UserDefaults.standard.set(engine.storedID, forKey: BrowserSearchEngine.storageKey)
    }

    func takeOverFromAgent() {
        agentActivityResetTask?.cancel()
        agentActivityResetTask = nil
        isAgentOperating = false
        agentActionStatus = ""
        if activeHandoff != nil {
            resolveHandoff(status: .cancelled)
        }
        managedTab(for: activeTabId)?.webView.stopLoading()
    }

    func navigateFromOmnibar(_ input: String) {
        lastNotice = nil
        do {
            let url = try BrowserURLPolicy.normalizeUserInput(input, searchEngine: searchEngine)
            let tab = managedTab(for: activeTabId) ?? createManagedTab(initialURL: nil, activate: true)
            if url.absoluteString == "about:blank" {
                tab.webView.loadHTMLString("", baseURL: nil)
            } else {
                tab.webView.load(URLRequest(url: url))
            }
        } catch {
            lastNotice = error.localizedDescription
        }
    }

    func goBackUI() {
        managedTab(for: activeTabId)?.webView.goBack()
    }

    func goForwardUI() {
        managedTab(for: activeTabId)?.webView.goForward()
    }

    func reloadOrStopUI() {
        guard let tab = managedTab(for: activeTabId) else { return }
        if tab.webView.isLoading {
            tab.webView.stopLoading()
        } else {
            tab.webView.reload()
        }
    }

    func toggleDesktopModeUI() {
        guard let tab = managedTab(for: activeTabId) else { return }
        tab.desktopMode.toggle()
        tab.webView.customUserAgent = tab.desktopMode ? Self.desktopUserAgent : Self.mobileUserAgent
        syncTabInfo(tab)
        if let url = tab.webView.url, url.absoluteString != "about:blank" {
            tab.webView.reload()
        }
    }

    func newTabUI(url: URL? = nil) {
        _ = createManagedTab(initialURL: url, activate: true)
    }

    func selectTabUI(_ tabId: String) {
        guard managedTabs.contains(where: { $0.id == tabId }) else { return }
        activeTabId = tabId
        parkAllWebViewsIfDetached()
    }

    func closeTabUI(_ tabId: String) {
        removeManagedTab(tabId)
    }

    func clearDataUI(scope: String = "all") {
        Task { @MainActor in
            _ = try? await clearData(scope: scope)
            lastNotice = scope == "cookies" ? "已清除站点 Cookie。" : "已清除浏览数据与 Cookie。"
        }
    }

    func completeHandoff() {
        resolveHandoff(status: .completed)
        isPresented = false
        parkAllWebViewsIfDetached()
    }

    func cancelHandoff() {
        resolveHandoff(status: .cancelled)
        isPresented = false
        parkAllWebViewsIfDetached()
    }

    func parkWebView(_ webView: WKWebView) {
        let host = ensureParkingView()
        // Prevent the hidden off-screen webView from inheriting window safeAreaInsets.top
        // (which otherwise pushes webpage content down and leaves a white band in PiP snapshots).
        if webView.scrollView.contentInsetAdjustmentBehavior != .never {
            webView.scrollView.contentInsetAdjustmentBehavior = .never
            webView.scrollView.contentInset = .zero
            webView.scrollView.scrollIndicatorInsets = .zero
            if webView.scrollView.contentOffset.y < 0 {
                webView.scrollView.setContentOffset(.zero, animated: false)
            }
        }
        if webView.superview !== host {
            webView.removeFromSuperview()
            webView.frame = host.bounds
            webView.autoresizingMask = [.flexibleWidth, .flexibleHeight]
            host.addSubview(webView)
        }
    }

    private func parkAllWebViewsIfDetached() {
        guard !isPresented else { return }
        for tab in managedTabs {
            parkWebView(tab.webView)
        }
    }

    private func ensureParkingView() -> UIView {
        if let existing = parkingView, existing.window != nil {
            return existing
        }
        let container = parkingView ?? UIView(frame: CGRect(x: -10_000, y: -10_000, width: 390, height: 844))
        container.isHidden = false
        container.alpha = 0.005
        container.isUserInteractionEnabled = false
        if let window = UIApplication.shared.connectedScenes
            .compactMap({ $0 as? UIWindowScene })
            .flatMap(\.windows)
            .first(where: { $0.isKeyWindow }) ?? UIApplication.shared.connectedScenes
            .compactMap({ $0 as? UIWindowScene })
            .flatMap(\.windows)
            .first {
            if container.superview !== window {
                window.insertSubview(container, at: 0)
            }
        }
        parkingView = container
        return container
    }

    // MARK: - Tab Lifecycle

    private func managedTab(for tabId: String?) -> ManagedTab? {
        if let tabId, !tabId.isEmpty {
            return managedTabs.first { $0.id == tabId }
        }
        return managedTabs.first { $0.id == activeTabId } ?? managedTabs.first
    }

    private func requireTab(for tabId: String?) throws -> ManagedTab {
        if let tab = managedTab(for: tabId) { return tab }
        if let tabId, !tabId.isEmpty {
            throw BrowserDriverError("tab_not_found", "未找到标签页：\(tabId)")
        }
        return createManagedTab(initialURL: nil, activate: true)
    }

    private func createManagedTab(
        initialURL: URL?,
        activate: Bool,
        configuration: WKWebViewConfiguration? = nil,
        desktopMode: Bool = false,
        loadInitialURL: Bool = true
    ) -> ManagedTab {
        let config: WKWebViewConfiguration
        if let configuration {
            // WebKit requires `webView(_:createWebViewWith:for:windowFeatures:)` to return a
            // WKWebView initialized with the exact `configuration` passed by WebKit; otherwise
            // WebKit throws NSInternalInconsistencyException and aborts the process.
            config = configuration
        } else {
            config = WKWebViewConfiguration()
            config.websiteDataStore = .default()
        }
        config.allowsInlineMediaPlayback = true
        config.preferences.javaScriptCanOpenWindowsAutomatically = true
        // Strictly no host message handlers attached to the external browser WebView.
        let webView = WKWebView(frame: CGRect(x: 0, y: 0, width: 390, height: 844), configuration: config)
        webView.customUserAgent = desktopMode ? Self.desktopUserAgent : Self.mobileUserAgent
        webView.allowsBackForwardNavigationGestures = true
        webView.navigationDelegate = self
        webView.uiDelegate = self

        let id = "tab-\(nextTabSeq)"
        nextTabSeq += 1
        let tab = ManagedTab(id: id, webView: webView)
        tab.desktopMode = desktopMode
        attachObservers(to: tab)
        managedTabs.append(tab)
        if activate || activeTabId.isEmpty {
            activeTabId = id
        }
        if !isPresented {
            parkWebView(webView)
        }
        syncAllTabs()
        if loadInitialURL, let initialURL, initialURL.absoluteString != "about:blank" {
            webView.load(URLRequest(url: initialURL))
        }
        return tab
    }

    private func removeManagedTab(_ tabId: String) {
        guard let idx = managedTabs.firstIndex(where: { $0.id == tabId }) else { return }
        let removed = managedTabs.remove(at: idx)
        removed.webView.stopLoading()
        removed.webView.navigationDelegate = nil
        removed.webView.uiDelegate = nil
        removed.webView.removeFromSuperview()
        for waiter in removed.loadWaiters {
            waiter.resume(throwing: BrowserDriverError("tab_closed", "标签页已关闭。"))
        }
        removed.loadWaiters.removeAll()

        if managedTabs.isEmpty {
            _ = createManagedTab(initialURL: nil, activate: true)
        } else if activeTabId == tabId {
            let nextIdx = min(idx, managedTabs.count - 1)
            activeTabId = managedTabs[nextIdx].id
        }
        syncAllTabs()
    }

    private func attachObservers(to tab: ManagedTab) {
        tab.titleObserver = tab.webView.observe(\.title, options: [.new]) { [weak self, weak tab] _, _ in
            Task { @MainActor in
                if let tab { self?.syncTabInfo(tab) }
            }
        }
        tab.urlObserver = tab.webView.observe(\.url, options: [.new]) { [weak self, weak tab] _, _ in
            Task { @MainActor in
                if let tab { self?.syncTabInfo(tab) }
            }
        }
        tab.loadingObserver = tab.webView.observe(\.isLoading, options: [.new]) { [weak self, weak tab] _, _ in
            Task { @MainActor in
                if let tab { self?.syncTabInfo(tab) }
            }
        }
        tab.progressObserver = tab.webView.observe(\.estimatedProgress, options: [.new]) { [weak self, weak tab] _, _ in
            Task { @MainActor in
                guard let self, let tab, tab.id == self.activeTabId else { return }
                self.progressModel.progress = tab.webView.estimatedProgress
            }
        }
        tab.backObserver = tab.webView.observe(\.canGoBack, options: [.new]) { [weak self, weak tab] _, _ in
            Task { @MainActor in
                if let tab { self?.syncTabInfo(tab) }
            }
        }
        tab.forwardObserver = tab.webView.observe(\.canGoForward, options: [.new]) { [weak self, weak tab] _, _ in
            Task { @MainActor in
                if let tab { self?.syncTabInfo(tab) }
            }
        }
    }

    private func syncAllTabs() {
        tabs = managedTabs.map { makeTabInfo($0) }
        syncHandoffMeta()
    }

    private func syncTabInfo(_ tab: ManagedTab) {
        let info = makeTabInfo(tab)
        if let idx = tabs.firstIndex(where: { $0.id == tab.id }) {
            tabs[idx] = info
        } else {
            syncAllTabs()
        }
        syncHandoffMeta()
    }

    private func syncHandoffMeta() {
        guard var handoff = activeHandoff,
              let tab = managedTab(for: handoff.tabId) else { return }
        let url = tab.webView.url?.absoluteString ?? "about:blank"
        let title = tab.webView.title?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        if handoff.url != url || handoff.title != title {
            handoff.url = url
            handoff.title = title
            activeHandoff = handoff
        }
    }

    private func makeTabInfo(_ tab: ManagedTab) -> BrowserTabInfo {
        BrowserTabInfo(
            id: tab.id,
            url: tab.webView.url?.absoluteString ?? "about:blank",
            title: tab.webView.title?.trimmingCharacters(in: .whitespacesAndNewlines) ?? "",
            isLoading: tab.webView.isLoading,
            canGoBack: tab.webView.canGoBack,
            canGoForward: tab.webView.canGoForward,
            desktopMode: tab.desktopMode
        )
    }

    private func makeSummary(_ tab: ManagedTab) -> BrowserTabSummary {
        BrowserTabSummary(
            tabId: tab.id,
            url: tab.webView.url?.absoluteString ?? "about:blank",
            title: tab.webView.title?.trimmingCharacters(in: .whitespacesAndNewlines) ?? "",
            active: tab.id == activeTabId,
            loading: tab.webView.isLoading,
            desktopMode: tab.desktopMode
        )
    }

    // MARK: - BrowserDriving Implementation

    func navigate(url: URL, tabId: String?, timeoutMs: Int) async throws -> BrowserActionResult {
        let tab = try requireTab(for: tabId)
        activeTabId = tab.id
        if !isPresented { parkWebView(tab.webView) }
        let host = url.host ?? url.absoluteString
        noteAgentActivity("正在打开 \(host)…", tab: tab)
        tab.webView.load(URLRequest(url: url))
        try await waitForLoad(tab: tab, timeoutMs: timeoutMs)
        noteAgentActivity("已打开 \(host)", tab: tab)
        captureMiniPreviewSnapshot(for: tab, force: true)
        return BrowserActionResult(
            tabId: tab.id,
            url: tab.webView.url?.absoluteString ?? url.absoluteString,
            title: tab.webView.title ?? ""
        )
    }

    func goBack(tabId: String?) async throws -> BrowserActionResult {
        let tab = try requireTab(for: tabId)
        guard tab.webView.canGoBack else {
            throw BrowserDriverError("cannot_go_back", "当前标签页没有上一页。")
        }
        tab.webView.goBack()
        try? await waitForLoad(tab: tab, timeoutMs: 12_000)
        return BrowserActionResult(tabId: tab.id, url: tab.webView.url?.absoluteString ?? "about:blank", title: tab.webView.title ?? "")
    }

    func goForward(tabId: String?) async throws -> BrowserActionResult {
        let tab = try requireTab(for: tabId)
        guard tab.webView.canGoForward else {
            throw BrowserDriverError("cannot_go_forward", "当前标签页没有下一页。")
        }
        tab.webView.goForward()
        try? await waitForLoad(tab: tab, timeoutMs: 12_000)
        return BrowserActionResult(tabId: tab.id, url: tab.webView.url?.absoluteString ?? "about:blank", title: tab.webView.title ?? "")
    }

    func reload(tabId: String?) async throws -> BrowserActionResult {
        let tab = try requireTab(for: tabId)
        tab.webView.reload()
        try await waitForLoad(tab: tab, timeoutMs: 20_000)
        return BrowserActionResult(tabId: tab.id, url: tab.webView.url?.absoluteString ?? "about:blank", title: tab.webView.title ?? "")
    }

    func snapshot(tabId: String?, scope: String, maxTextChars: Int, maxElements: Int) async throws -> BrowserSnapshotResult {
        let tab = try requireTab(for: tabId)
        if !isPresented { parkWebView(tab.webView) }
        noteAgentActivity("正在读取页面…", tab: tab)
        let raw = try await evalJSONString(tab: tab, script: BrowserAutomationScripts.snapshot(scope: scope, maxTextChars: maxTextChars, maxElements: maxElements))
        let json = try JSONValue.parse(Data(raw.utf8))
        let url = json["url"]?.stringValue ?? tab.webView.url?.absoluteString ?? "about:blank"
        let title = json["title"]?.stringValue ?? tab.webView.title ?? ""
        let moreBelow: Bool = {
            if case .bool(let b) = json["moreBelow"] { return b }
            return false
        }()
        let text = json["text"]?.stringValue ?? ""
        let rawElements = json["elements"]?.arrayValue ?? []
        let elements: [BrowserElementInfo] = rawElements.compactMap { item in
            guard let ref = item["ref"]?.stringValue, let tag = item["tag"]?.stringValue else { return nil }
            let disabled: Bool = {
                if case .bool(let b) = item["disabled"] { return b }
                return false
            }()
            let checked: Bool? = {
                if case .bool(let b) = item["checked"] { return b }
                return nil
            }()
            return BrowserElementInfo(
                ref: ref,
                tag: tag,
                role: item["role"]?.stringValue ?? "",
                type: item["type"]?.stringValue ?? "",
                name: item["name"]?.stringValue ?? "",
                value: item["value"]?.stringValue ?? "",
                placeholder: item["placeholder"]?.stringValue ?? "",
                href: item["href"]?.stringValue ?? "",
                disabled: disabled,
                checked: checked
            )
        }
        return BrowserSnapshotResult(
            tabId: tab.id,
            url: url,
            title: title,
            loading: tab.webView.isLoading,
            desktopMode: tab.desktopMode,
            scope: scope,
            moreBelow: moreBelow,
            elements: elements,
            text: text
        )
    }

    func click(target: String, tabId: String?) async throws -> BrowserActionResult {
        let tab = try requireTab(for: tabId)
        noteAgentActivity("正在点击元素…", tab: tab)
        let detail = try await runMutationScript(tab: tab, script: BrowserAutomationScripts.click(target: target))
        try? await Task.sleep(for: .milliseconds(350))
        captureMiniPreviewSnapshot(for: tab, force: true)
        return BrowserActionResult(tabId: tab.id, url: tab.webView.url?.absoluteString ?? "about:blank", title: tab.webView.title ?? "", detail: detail)
    }

    func fill(target: String?, text: String, clear: Bool, submit: Bool, tabId: String?) async throws -> BrowserActionResult {
        let tab = try requireTab(for: tabId)
        noteAgentActivity(submit ? "正在填写并提交…" : "正在填写内容…", tab: tab)
        let detail = try await runMutationScript(tab: tab, script: BrowserAutomationScripts.fill(target: target, text: text, clear: clear, submit: submit))
        if submit {
            try? await Task.sleep(for: .milliseconds(450))
        }
        captureMiniPreviewSnapshot(for: tab, force: true)
        return BrowserActionResult(tabId: tab.id, url: tab.webView.url?.absoluteString ?? "about:blank", title: tab.webView.title ?? "", detail: detail)
    }

    func press(key: String, target: String?, tabId: String?) async throws -> BrowserActionResult {
        let tab = try requireTab(for: tabId)
        noteAgentActivity("正在发送按键…", tab: tab)
        let detail = try await runMutationScript(tab: tab, script: BrowserAutomationScripts.press(key: key, target: target))
        try? await Task.sleep(for: .milliseconds(250))
        return BrowserActionResult(tabId: tab.id, url: tab.webView.url?.absoluteString ?? "about:blank", title: tab.webView.title ?? "", detail: detail)
    }

    func selectOption(target: String, value: String?, label: String?, index: Int?, tabId: String?) async throws -> BrowserActionResult {
        let tab = try requireTab(for: tabId)
        noteAgentActivity("正在选择选项…", tab: tab)
        let detail = try await runMutationScript(tab: tab, script: BrowserAutomationScripts.selectOption(target: target, value: value, label: label, index: index))
        return BrowserActionResult(tabId: tab.id, url: tab.webView.url?.absoluteString ?? "about:blank", title: tab.webView.title ?? "", detail: detail)
    }

    func scroll(direction: String, amount: Int, selector: String?, tabId: String?) async throws -> BrowserActionResult {
        let tab = try requireTab(for: tabId)
        noteAgentActivity("正在滚动页面…", tab: tab)
        let detail = try await runMutationScript(tab: tab, script: BrowserAutomationScripts.scroll(direction: direction, amount: amount, selector: selector))
        return BrowserActionResult(tabId: tab.id, url: tab.webView.url?.absoluteString ?? "about:blank", title: tab.webView.title ?? "", detail: detail)
    }

    func waitFor(selector: String?, urlContains: String?, expression: String?, timeoutMs: Int, tabId: String?) async throws -> BrowserActionResult {
        let tab = try requireTab(for: tabId)
        let deadline = ContinuousClock.now + .milliseconds(timeoutMs)
        if selector == nil && urlContains == nil && expression == nil {
            try await Task.sleep(for: .milliseconds(min(timeoutMs, 10_000)))
            return BrowserActionResult(tabId: tab.id, url: tab.webView.url?.absoluteString ?? "about:blank", title: tab.webView.title ?? "", detail: "waited")
        }
        let script = BrowserAutomationScripts.waitCheck(selector: selector, urlContains: urlContains, expression: expression)
        while true {
            try Task.checkCancellation()
            if let raw = try? await evalJSONString(tab: tab, script: script),
               let json = try? JSONValue.parse(Data(raw.utf8)),
               case .bool(true) = json["ready"] {
                return BrowserActionResult(
                    tabId: tab.id,
                    url: json["url"]?.stringValue ?? tab.webView.url?.absoluteString ?? "about:blank",
                    title: json["title"]?.stringValue ?? tab.webView.title ?? "",
                    detail: "condition_met"
                )
            }
            if ContinuousClock.now >= deadline {
                throw BrowserDriverError("wait_timeout", "等待页面条件超时（\(timeoutMs)ms）。")
            }
            try await Task.sleep(for: .milliseconds(200))
        }
    }

    func fetch(url: String, method: String, headers: [String: String], body: String?, timeoutMs: Int, tabId: String?) async throws -> BrowserFetchResult {
        let tab = try requireTab(for: tabId)
        noteAgentActivity("正在发起页面请求…", tab: tab)
        let jsBody = BrowserAutomationScripts.pageFetchAsyncBody(url: url, method: method, headers: headers, body: body, timeoutMs: timeoutMs)
        let rawAny = try await tab.webView.callAsyncJavaScript(jsBody, arguments: [:], in: nil, contentWorld: .page)
        guard let raw = rawAny as? String else {
            throw BrowserDriverError("fetch_failed", "页面 fetch 未返回有效响应。")
        }
        let json = try JSONValue.parse(Data(raw.utf8))
        if let err = json["error"]?.stringValue {
            throw BrowserDriverError("fetch_failed", err)
        }
        let ok: Bool = {
            if case .bool(let b) = json["ok"] { return b }
            return false
        }()
        let status: Int = {
            if case .number(let n) = json["status"] { return Int(n) }
            return 0
        }()
        var respHeaders: [String: String] = [:]
        if let obj = json["headers"]?.objectValue {
            for (k, v) in obj {
                if let s = v.stringValue { respHeaders[k] = s }
            }
        }
        return BrowserFetchResult(
            ok: ok,
            status: status,
            statusText: json["statusText"]?.stringValue ?? "",
            url: json["url"]?.stringValue ?? url,
            headers: respHeaders,
            body: json["body"]?.stringValue ?? ""
        )
    }

    func evaluate(expression: String, tabId: String?) async throws -> String {
        let tab = try requireTab(for: tabId)
        noteAgentActivity("正在执行页面脚本…", tab: tab)
        let raw = try await evalJSONString(tab: tab, script: BrowserAutomationScripts.evaluate(expression: expression))
        let json = try JSONValue.parse(Data(raw.utf8))
        if case .bool(false) = json["ok"] {
            throw BrowserDriverError("eval_failed", json["error"]?.stringValue ?? "JS 执行失败。")
        }
        return json["value"]?.stringValue ?? ""
    }

    func screenshot(tabId: String?) async throws -> BrowserScreenshotResult {
        let tab = try requireTab(for: tabId)
        if !isPresented { parkWebView(tab.webView) }
        let config = WKSnapshotConfiguration()
        config.snapshotWidth = 720
        let image: UIImage = try await withCheckedThrowingContinuation { cont in
            tab.webView.takeSnapshot(with: config) { img, error in
                if let error {
                    cont.resume(throwing: error)
                } else if let img {
                    cont.resume(returning: img)
                } else {
                    cont.resume(throwing: BrowserDriverError("screenshot_failed", "未能截取浏览器画面。"))
                }
            }
        }
        guard let jpeg = image.jpegData(compressionQuality: 0.72) else {
            throw BrowserDriverError("screenshot_failed", "无法编码浏览器截图。")
        }
        return BrowserScreenshotResult(
            tabId: tab.id,
            url: tab.webView.url?.absoluteString ?? "about:blank",
            title: tab.webView.title ?? "",
            mimeType: "image/jpeg",
            data: jpeg,
            width: Int(image.size.width * image.scale),
            height: Int(image.size.height * image.scale)
        )
    }

    func listTabs() async throws -> [BrowserTabSummary] {
        managedTabs.map { makeSummary($0) }
    }

    func newTab(url: URL?, activate: Bool) async throws -> BrowserTabSummary {
        let tab = createManagedTab(initialURL: url, activate: activate)
        if let url, url.absoluteString != "about:blank" {
            try? await waitForLoad(tab: tab, timeoutMs: 20_000)
        }
        return makeSummary(tab)
    }

    func switchTab(tabId: String) async throws -> BrowserTabSummary {
        let tab = try requireTab(for: tabId)
        activeTabId = tab.id
        syncAllTabs()
        return makeSummary(tab)
    }

    func closeTab(tabId: String) async throws -> [BrowserTabSummary] {
        guard managedTabs.contains(where: { $0.id == tabId }) else {
            throw BrowserDriverError("tab_not_found", "未找到标签页：\(tabId)")
        }
        removeManagedTab(tabId)
        return managedTabs.map { makeSummary($0) }
    }

    func clearData(scope: String) async throws -> String {
        let store = WKWebsiteDataStore.default()
        let types: Set<String> = scope == "cookies"
            ? [WKWebsiteDataTypeCookies]
            : WKWebsiteDataStore.allWebsiteDataTypes()
        await store.removeData(ofTypes: types, modifiedSince: .distantPast)
        return scope == "cookies" ? "已清除 Cookie。" : "已清除全部浏览数据与 Cookie。"
    }

    func handoffToUser(reason: String, url: URL?, tabId: String?, timeoutSeconds: Int) async throws -> BrowserUserHandoffResult {
        let tab = try requireTab(for: tabId)
        activeTabId = tab.id
        if let url {
            tab.webView.load(URLRequest(url: url))
            try? await waitForLoad(tab: tab, timeoutMs: 12_000)
        }
        resolveHandoff(status: .cancelled)
        let currentURL = tab.webView.url?.absoluteString ?? url?.absoluteString ?? "about:blank"
        let currentTitle = tab.webView.title?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        activeHandoff = BrowserHandoffBanner(
            id: UUID().uuidString,
            reason: reason,
            tabId: tab.id,
            url: currentURL,
            title: currentTitle
        )
        isMiniPreviewAvailable = true
        isMiniPreviewDismissed = false
        agentActionStatus = "等待你的操作"
        captureMiniPreviewSnapshot(for: tab, force: true)

        return await withCheckedContinuation { cont in
            handoffContinuation = cont
            handoffTimeoutTask?.cancel()
            handoffTimeoutTask = Task { @MainActor [weak self] in
                try? await Task.sleep(for: .seconds(timeoutSeconds))
                self?.resolveHandoff(status: .timeout)
            }
        }
    }

    func cancelPendingUserHandoff() async {
        resolveHandoff(status: .cancelled)
    }

    private func resolveHandoff(status: BrowserUserHandoffStatus) {
        handoffTimeoutTask?.cancel()
        handoffTimeoutTask = nil
        let handoff = activeHandoff
        activeHandoff = nil
        guard let cont = handoffContinuation else { return }
        handoffContinuation = nil
        let tab = managedTab(for: handoff?.tabId) ?? managedTab(for: activeTabId)
        cont.resume(returning: BrowserUserHandoffResult(
            status: status,
            tabId: tab?.id ?? handoff?.tabId ?? activeTabId,
            url: tab?.webView.url?.absoluteString ?? handoff?.url ?? "about:blank",
            title: tab?.webView.title?.trimmingCharacters(in: .whitespacesAndNewlines) ?? handoff?.title ?? ""
        ))
    }

    // MARK: - JS & Load Wait Helpers

    private func evalJSONString(tab: ManagedTab, script: String) async throws -> String {
        let raw = try await tab.webView.evaluateJavaScript(script)
        if let str = raw as? String { return str }
        throw BrowserDriverError("eval_unexpected", "脚本未返回字符串结果。")
    }

    private func runMutationScript(tab: ManagedTab, script: String) async throws -> String {
        let raw = try await evalJSONString(tab: tab, script: script)
        let json = try JSONValue.parse(Data(raw.utf8))
        if case .bool(false) = json["ok"] {
            let code = json["code"]?.stringValue?.trimmingCharacters(in: .whitespacesAndNewlines)
            throw BrowserDriverError(
                (code?.isEmpty == false) ? code! : "action_failed",
                json["error"]?.stringValue ?? "页面操作失败。"
            )
        }
        return json["detail"]?.stringValue ?? ""
    }

    private func waitForLoad(tab: ManagedTab, timeoutMs: Int) async throws {
        if !tab.webView.isLoading { return }
        try await withThrowingTaskGroup(of: Void.self) { group in
            group.addTask { @MainActor in
                try await withCheckedThrowingContinuation { (cont: CheckedContinuation<Void, Error>) in
                    if !tab.webView.isLoading {
                        cont.resume()
                    } else {
                        tab.loadWaiters.append(cont)
                    }
                }
            }
            group.addTask {
                try await Task.sleep(for: .milliseconds(timeoutMs))
                await MainActor.run {
                    // Ego-lite pattern: stop timed-out navigation so the page stays usable.
                    tab.webView.stopLoading()
                }
                throw BrowserDriverError("navigation_timeout", "页面加载超时（\(timeoutMs)ms），已停止当前加载。")
            }
            defer { group.cancelAll() }
            try await group.next()
        }
    }

    private func finishLoadWaiters(for webView: WKWebView, error: Error? = nil) {
        guard let tab = managedTabs.first(where: { $0.webView === webView }) else { return }
        let waiters = tab.loadWaiters
        tab.loadWaiters.removeAll()
        for waiter in waiters {
            if let error {
                waiter.resume(throwing: error)
            } else {
                waiter.resume()
            }
        }
        syncTabInfo(tab)
    }
}

// MARK: - WKNavigationDelegate & WKUIDelegate

extension AppBrowserController: WKNavigationDelegate, WKUIDelegate {
    func webView(_ webView: WKWebView, decidePolicyFor navigationAction: WKNavigationAction) async -> WKNavigationActionPolicy {
        guard let url = navigationAction.request.url else { return .cancel }
        let raw = url.absoluteString
        if raw.isEmpty || raw.lowercased() == "about:blank" { return .allow }
        // Allow sub-frame non-HTTP resources only when not targeting loopback.
        do {
            _ = try BrowserURLPolicy.validate(raw, allowAboutBlank: true)
            return .allow
        } catch {
            // Silently ignore app-launch schemes (e.g. zhihu://, intent://, weixin://)
            // fired automatically by mobile sites; only surface notices for blocked http(s) targets.
            let scheme = url.scheme?.lowercased() ?? ""
            if navigationAction.targetFrame?.isMainFrame == true,
               (scheme == "http" || scheme == "https") {
                lastNotice = error.localizedDescription
            }
            return .cancel
        }
    }

    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        finishLoadWaiters(for: webView)
        if let tab = managedTabs.first(where: { $0.webView === webView }),
           tab.id == activeTabId,
           let url = webView.url?.absoluteString,
           !url.isEmpty, url != "about:blank" {
            isMiniPreviewAvailable = true
            if !isPresented {
                captureMiniPreviewSnapshot(for: tab, force: true)
                // Follow-up capture after client-side CSS/JS hydration paints (e.g. GitHub hero).
                Task { @MainActor [weak self, weak tab] in
                    try? await Task.sleep(for: .milliseconds(700))
                    guard let self, let tab, !self.isPresented, tab.id == self.activeTabId else { return }
                    self.captureMiniPreviewSnapshot(for: tab, force: true)
                }
            }
        }
    }

    func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
        let nsErr = error as NSError
        if nsErr.domain == NSURLErrorDomain && nsErr.code == NSURLErrorCancelled {
            finishLoadWaiters(for: webView)
            return
        }
        finishLoadWaiters(for: webView, error: BrowserDriverError("navigation_failed", error.localizedDescription))
    }

    func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
        let nsErr = error as NSError
        if nsErr.domain == NSURLErrorDomain && nsErr.code == NSURLErrorCancelled {
            finishLoadWaiters(for: webView)
            return
        }
        finishLoadWaiters(for: webView, error: BrowserDriverError("navigation_failed", error.localizedDescription))
    }

    func webView(_ webView: WKWebView, createWebViewWith configuration: WKWebViewConfiguration,
                 for navigationAction: WKNavigationAction, windowFeatures: WKWindowFeatures) -> WKWebView? {
        if let url = navigationAction.request.url {
            let raw = url.absoluteString
            if !raw.isEmpty && raw.lowercased() != "about:blank" {
                guard (try? BrowserURLPolicy.validate(raw, allowAboutBlank: true)) != nil else {
                    return nil
                }
            }
        }
        let parentDesktopMode = managedTabs.first(where: { $0.webView === webView })?.desktopMode ?? false
        // Must create the new WKWebView with WebKit's exact `configuration` and let WebKit
        // execute `navigationAction.request` itself rather than calling `webView.load` manually.
        let tab = createManagedTab(
            initialURL: nil,
            activate: true,
            configuration: configuration,
            desktopMode: parentDesktopMode,
            loadInitialURL: false
        )
        return tab.webView
    }

    func webViewDidClose(_ webView: WKWebView) {
        if let tab = managedTabs.first(where: { $0.webView === webView }) {
            removeManagedTab(tab.id)
        }
    }
}
