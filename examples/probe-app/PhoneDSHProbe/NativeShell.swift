// SPDX-License-Identifier: MIT
// NativeShell.swift
// 原生外壳的骨架（重构第一步）：底部四标签 对话 / 会话 / 工作区 / 设置。
// 会话占一格是产品决定（高频检索）；定时任务并进会话页的第二段。

import ProbeKit
import SwiftUI
import PhoneDSH
import PhoneDSHADB
import PhoneDSHAgentCore
import UIKit

/// The four places the native shell can be. Chat owns the composed turn;
/// Sessions owns history + scheduled runs; Workspace owns files and the
/// workbench; Settings owns every switch in the app.
enum NativeTab: String, CaseIterable, Identifiable {
    case chat, sessions, workspace, settings

    var id: String { rawValue }

    var title: String {
        switch self {
        case .chat: return "对话"
        case .sessions: return "会话"
        case .workspace: return "工作区"
        case .settings: return "设置"
        }
    }

    var systemImage: String {
        switch self {
        case .chat: return "bubble.left.and.bubble.right"
        case .sessions: return "clock.arrow.circlepath"
        case .workspace: return "folder"
        case .settings: return "gearshape"
        }
    }
}

/// One set of numbers for every native screen header, so the four tabs land on
/// the same baseline instead of each page inventing its own inset.
enum NativeHeaderStyle {
    static let barHeight: CGFloat = 44
    static let horizontalInset: CGFloat = 16
    static let titleSize: CGFloat = 17
    static let statusDot: CGFloat = 8
}

/// Green means the configured host is running; amber marks missing model
/// configuration or a parked host, and grey means stopped.
struct RunStatusDot: View {
    let started: Bool
    let parked: Bool
    let needsModelConfiguration: Bool

    private var color: Color {
        if needsModelConfiguration || parked { return NativeParityTokens.warning }
        return started
            ? HomeSpec.success
            : Color(uiColor: .tertiaryLabel)
    }

    private var label: String {
        if needsModelConfiguration { return "待配置模型服务" }
        if parked { return "后台暂停" }
        return started ? "运行中" : ""
    }

    var body: some View {
        HStack(spacing: 5) {
            Circle()
                .fill(color)
                .frame(width: NativeHeaderStyle.statusDot, height: NativeHeaderStyle.statusDot)
            if !label.isEmpty {
                Text(label)
                    .font(.system(size: 11))
                    .foregroundStyle(.secondary)
            }
        }
        .accessibilityElement(children: .combine)
        .accessibilityLabel(label.isEmpty ? "运行状态" : label)
        .padding(.trailing, 4)
    }
}

/// Pure post-layout horizontal translation (`ProjectionTransform`) that
/// animates smoothly at 120Hz via `Animatable` and keeps `chatPeekShield`
/// hit-testing aligned without shifting Layer 2's SwiftUI layout frame across
/// the window's horizontal safe-area boundary (which otherwise causes SwiftUI's
/// safe-area expander to stretch `NavigationStack` / `UIScrollView` width from
/// `466pt` up to `550pt` as the sheet crosses `x ∈ [-84, 0)` on devices with
/// horizontal safe areas).
private struct HorizontalLayerTransform: GeometryEffect {
    var x: CGFloat

    var animatableData: CGFloat {
        get { x }
        set { x = newValue }
    }

    func effectValue(size: CGSize) -> ProjectionTransform {
        ProjectionTransform(CGAffineTransform(translationX: x, y: 0))
    }
}

/// Which layer is revealed in the three-layer spatial shell:
/// left sidebar (Bot / Sessions), centered elevated main chat, or right "我的".
private enum ShellPanelState: Equatable {
    case sidebar
    case chat
    case settings
}

/// Wide windows keep sessions beside the conversation; compact windows use a
/// Discord/ChatGPT-style three-layer recessed reveal shell with 1:1 horizontal
/// drag (right drag -> sidebar, left drag -> 我的).
struct NativeShell: View {
    init() {
        // HomeSpec chrome for every list, pushed page and sheet: #F7F7F7 page,
        // white rows, a flat navigation bar.
        HomeAppearance.apply()
    }

    @State private var panelState: ShellPanelState = NativeDebugDefaults.drawerOpen(
        environment: ProcessInfo.processInfo.environment) ? .sidebar : .chat
    /// Primary workspace mode: Bot or DSH (`tasks`). Every launch opens on Bot;
    /// the Bot page restores the last selected Bot while it connects. Switching
    /// between Bot and DSH lives in the bottom bar of "我的" (`SettingsPage`),
    /// while "发现" (`ConnectorsPage`) opens from the Bot header's radio button.
    @State private var selectedTab: HomeTab = .bot
    @Namespace private var workspaceTabNamespace
    /// Tabs whose root page is covered by a pushed page.
    @State private var pushedTabs: Set<HomeTab> = []
    @State private var sidebarCollapsed = false
    /// Interactive 1:1 horizontal drag tracking.
    @State private var isDraggingShell = false
    @State private var dragStartBaseX: CGFloat = 0
    @State private var dragTranslation: CGFloat = 0
    @State private var dragAxisHorizontal: Bool? = nil
    /// Keeps the closing under-layer mounted until the 0.28s close transition
    /// finishes so it never pops away underneath the returning chat sheet.
    @State private var lastRevealedSide: ShellPanelState = .chat
    @State private var hideUnderLayerTask: Task<Void, Never>?
    /// Controlled navigation path for the right "我的" NavigationStack. Mutates
    /// synchronously at `t = 0ms` when any `NavigationLink(value:)` is tapped,
    /// eliminating the 0.35s `onDisappear` delay and two-stage jump.
    @State private var meNavPath = NavigationPath()
    /// True while a level-2/3 page is pushed inside "我的"'s NavigationStack;
    /// slides the 44pt peeking chat strip fully off-screen (`-screenWidth - 28`)
    /// so the subpage and its `< 我的` back button get full 100% width unobstructed.
    @State private var meSubpageActive = false
    @State private var preferences = NativeChatPreferences.shared
    @State private var notificationRouter = BotNotificationRouter.shared
    @Environment(\.workspaceModels) private var models
    /// Shared app state. The Bot page's scene/tab pause is derived from it here;
    /// the app's only scene-phase observer updates it. The Bot avatar's
    /// off-screen/background pause reads the same value.
    @Environment(AppModel.self) private var appModel
    private let drawerWidth: CGFloat = 320
    #if DEBUG
    @State private var preview = PreviewScreen.requested
    @State private var resumeOnboarding = PreviewScreen.requested == nil && OnboardingResumeStore.shouldResume
    @State private var debugPCLinkScreen: String? = {
        let value = ProcessInfo.processInfo.environment["PDSH_PCLINK_SCREEN"]
        return value?.isEmpty == false ? value : nil
    }()
    #else
    @State private var resumeOnboarding = OnboardingResumeStore.shouldResume
    #endif
    @State private var showFirstRunOnboarding = false

    @State private var inlineTopBar: HomeInlineTopBar?

    private static let openAnimation = Animation.timingCurve(0.20, 0.92, 0.28, 1.00, duration: 0.34)
    private static let closeAnimation = Animation.timingCurve(0.25, 0.95, 0.32, 1.00, duration: 0.28)

    var body: some View {
        GeometryReader { proxy in
            // `GeometryReader` stays outside `.ignoresSafeArea()` so
            // `proxy.safeAreaInsets` reports the unmoving window safe area,
            // while the inner full-bleed `ZStack` spans the entire window.
            // Using `proxy.size.width` alone truncated `screenWidth`/`chatWidth`
            // on devices with horizontal safe areas (e.g. iPhone19,4 trailing=84pt),
            // causing `NavigationStack`/`ScrollView` to collapse by 84pt and
            // reflow transcript height the instant horizontal drag began.
            let fullWidth = max(1, proxy.size.width + proxy.safeAreaInsets.leading + proxy.safeAreaInsets.trailing)
            // Leave at least 580 points for the conversation beside the sidebar.
            let usesSidebar = fullWidth >= drawerWidth + 580
            let sidebarVisible = usesSidebar && !sidebarCollapsed
            let screenWidth = fullWidth
            let sidebarMaxX = max(1, min(screenWidth - HomeSpec.shellMinSidebarPeek, HomeSpec.shellSidebarMaxWidth))
            let settingsMaxX = max(1, min(screenWidth - HomeSpec.shellMinSettingsPeek, HomeSpec.shellSettingsMaxWidth))
            let sidebarTrailingInset = (screenWidth - sidebarMaxX) + HomeSpec.shellUnderEdgeGap
            let settingsLeadingInset = (screenWidth - settingsMaxX) + 8

            let offscreenLeftX = -(screenWidth + 28)
            let baseX: CGFloat = {
                if usesSidebar {
                    switch panelState {
                    case .settings: return meSubpageActive ? offscreenLeftX : -settingsMaxX
                    case .sidebar, .chat: return 0
                    }
                }
                switch panelState {
                case .sidebar: return sidebarMaxX
                case .chat: return 0
                case .settings: return meSubpageActive ? offscreenLeftX : -settingsMaxX
                }
            }()
            let minClampX: CGFloat = meSubpageActive ? offscreenLeftX : -settingsMaxX
            let maxClampX: CGFloat = usesSidebar ? 0 : sidebarMaxX
            let rawX = isDraggingShell ? (dragStartBaseX + dragTranslation) : baseX
            let currentX = min(maxClampX, max(minClampX, rawX))
            let activeMaxX: CGFloat = currentX >= 0 ? sidebarMaxX : settingsMaxX
            let progress = min(1, abs(currentX) / activeMaxX)

            // Strictly mutually exclusive under-layer selection: left sidebar
            // and right "我的" can never be visible at the same time.
            let activeUnderSide: ShellPanelState? = {
                if currentX > 0.5 { return usesSidebar ? nil : .sidebar }
                if currentX < -0.5 { return .settings }
                if panelState == .sidebar && !usesSidebar { return .sidebar }
                if panelState == .settings { return .settings }
                if lastRevealedSide == .sidebar && !usesSidebar { return .sidebar }
                if lastRevealedSide == .settings { return .settings }
                return nil
            }()
            let showSidebarUnder = activeUnderSide == .sidebar
            let showSettingsUnder = activeUnderSide == .settings
            let chatRevealingLeft = currentX > 0.5
            let chatRevealingRight = currentX < -0.5
            let visiblePeekProgress = meSubpageActive ? 0 : progress
            let isPeeking = visiblePeekProgress > 0.005
            let chatShape = RoundedRectangle(cornerRadius: isPeeking ? HomeSpec.shellCornerRadius : 0, style: .continuous)
            let panelOpen = usesSidebar
                ? Binding(get: { !sidebarCollapsed }, set: { sidebarCollapsed = !$0 })
                : Binding(get: { panelState == .sidebar }, set: { setPanelState($0 ? .sidebar : .chat) })

            let chatWidth = max(0, screenWidth - (sidebarVisible ? drawerWidth : 0))
            let baseSidebarOffset: CGFloat = sidebarVisible ? drawerWidth : 0
            ZStack(alignment: .topLeading) {
                // LAYER 1: Recessed backdrop + pre-warmed left sidebar & right "我的"
                HomeSpec.recessedPage.ignoresSafeArea()

                if !usesSidebar {
                    let sidebarTopInset = inlineTopBar.map { max(0, $0.topPadding - 8) } ?? proxy.safeAreaInsets.top
                    sidebarUnderLayer(panelOpen: panelOpen,
                                      topInset: sidebarTopInset,
                                      bottomInset: proxy.safeAreaInsets.bottom + HomeSpec.shellFloatingBarScrollInset,
                                      screenWidth: screenWidth,
                                      trailingSafeInset: sidebarTrailingInset,
                                      parallaxOffset: 0,
                                      veilOpacity: 0,
                                      interactive: showSidebarUnder && panelState == .sidebar && !isDraggingShell)
                        .opacity(showSidebarUnder ? 1 : 0)
                }

                if showSettingsUnder {
                    settingsUnderLayer(screenWidth: screenWidth,
                                       leadingSafeInset: settingsLeadingInset,
                                       bottomInset: 0,
                                       parallaxOffset: 0,
                                       veilOpacity: 0,
                                       interactive: panelState == .settings && !isDraggingShell)
                }

                // Wide-screen persistent sidebar beside the chat column
                if usesSidebar {
                    let drawerTopInset = inlineTopBar.map { max(0, $0.topPadding - 8) } ?? proxy.safeAreaInsets.top
                    drawerPanel(panelOpen: panelOpen,
                                topInset: drawerTopInset,
                                bottomInset: proxy.safeAreaInsets.bottom,
                                panelWidth: drawerWidth,
                                usesSidebar: true,
                                sidebarVisible: sidebarVisible)
                }

                // LAYER 2: Elevated main chat sheet. Its container frame stays
                // locked to `chatWidth` (full window width when compact), and
                // `HorizontalLayerTransform` (`GeometryEffect` / `ProjectionTransform`)
                // translates it post-layout so SwiftUI's safe-area solver never
                // sees `NavigationStack` / `ScrollView` crossing the window's
                // horizontal safe-area edge while `stableHorizontalSafeAreaContainer`
                // hard-locks the inner content column width.
                ZStack {
                    tabPages(usesSidebar: usesSidebar, sidebarVisible: sidebarVisible,
                             chatWidth: chatWidth,
                             bottomInset: proxy.safeAreaInsets.bottom,
                             horizontalSafeLeading: proxy.safeAreaInsets.leading,
                             horizontalSafeTrailing: proxy.safeAreaInsets.trailing)
                        .environment(\.homeShellTopBarMotion,
                                     HomeShellTopBarMotion(offsetX: currentX, settingsMaxX: settingsMaxX))
                        .animation(nil, value: selectedTab)
                        .allowsHitTesting(panelState == .chat && !isDraggingShell)
                        .accessibilityHidden(panelState != .chat)

                    chatPeekShield(progress: visiblePeekProgress,
                                   handleOnLeadingEdge: chatRevealingLeft,
                                   interactive: panelState != .chat && !isDraggingShell && !meSubpageActive,
                                   sidebarMaxX: sidebarMaxX,
                                   settingsMaxX: settingsMaxX)
                }
                .frame(width: chatWidth)
                .frame(maxHeight: .infinity)
                .clipShape(chatShape)
                .overlay {
                    chatShape
                        .strokeBorder(HomeSpec.elevatedEdge.opacity(visiblePeekProgress), lineWidth: 0.75)
                        .allowsHitTesting(false)
                }
                .background {
                    chatShape
                        .fill(HomeSpec.elevatedChat)
                        .homeElevatedChatShadow(light: colorScheme != .dark,
                                                progress: visiblePeekProgress,
                                                revealingLeft: chatRevealingLeft,
                                                revealingRight: chatRevealingRight)
                }
                .modifier(HorizontalLayerTransform(x: baseSidebarOffset + currentX))
            }
            // LAYER 3: Mini centered Liquid Glass Bot | DSH pill (182×44pt)
            // anchored strictly to the bottom-leading sidebar area so it never
            // spans a full-height hit-test container over the drawer header,
            // rising 1:1 only when the left sidebar opens and staying hidden on
            // main chat & right "我的".
            .overlay(alignment: .bottomLeading) {
                if !usesSidebar && ProductSurface.showsDSHWorkspace {
                    let tabBarProgress: CGFloat = currentX > 0.5 ? min(1, currentX / sidebarMaxX) : 0
                    let pillBottomMargin = max(proxy.safeAreaInsets.bottom, 20) + 6
                    HStack(spacing: 0) {
                        Spacer(minLength: 0)
                        shellWorkspaceTabBar()
                        Spacer(minLength: 0)
                    }
                    .frame(width: sidebarMaxX)
                    .padding(.bottom, pillBottomMargin)
                    .offset(y: 16 * (1 - tabBarProgress))
                    .scaleEffect(0.96 + 0.04 * tabBarProgress, anchor: .bottom)
                    .opacity(Double(tabBarProgress))
                    .allowsHitTesting(tabBarProgress > 0.5 && !isDraggingShell)
                    .accessibilityHidden(tabBarProgress <= 0.5)
                }
            }
            .environment(\.homeInlineTopBar, inlineTopBar)
            .background {
                HomeWindowTopBarProbe { next in
                    guard inlineTopBar != next else { return }
                    if inlineTopBar != nil && next != nil {
                        withAnimation(.easeInOut(duration: 0.22)) {
                            inlineTopBar = next
                        }
                    } else {
                        inlineTopBar = next
                    }
                }
                .allowsHitTesting(false)
                .ignoresSafeArea()
            }
            .simultaneousGesture(
                shellHorizontalDrag(sidebarMaxX: sidebarMaxX, settingsMaxX: settingsMaxX, currentBaseX: baseX),
                including: (!usesSidebar && !meSubpageActive) ? .all : .subviews
            )
            .ignoresSafeArea()
            .preferredColorScheme(preferences.appearance.colorScheme)
            .onChange(of: meNavPath.isEmpty) { _, isEmpty in
                let active = !isEmpty
                guard meSubpageActive != active else { return }
                withAnimation(active ? Self.openAnimation : Self.closeAnimation) {
                    meSubpageActive = active
                }
            }
            // 我的 is built once under the chat, so its rows don't appear again
            // when a swipe reveals it: read the balance on every reveal,
            // the same as the 我的 button does.
            .onChange(of: panelState) { _, state in
                if state == .settings { Task { await CloudCreditsCenter.shared.refresh() } }
            }
            .onChange(of: usesSidebar) { _, wide in
                if wide && panelState == .sidebar {
                    panelState = .chat
                }
                isDraggingShell = false
                dragTranslation = 0
                dragAxisHorizontal = nil
            }
            // A local notification tap can launch the App on any tab. Route the
            // one pending link after the Bot stack and composition exist.
            .task { await routePendingNotification() }
            .onChange(of: notificationRouter.pendingDeepLink) { _, _ in
                Task { await routePendingNotification() }
            }
        }
        #if DEBUG
        // `-uiPreview <screen>` lands straight on one screen, so review passes
        // never depend on taps or swipes. Names match docs/screen-inventory.md.
        .fullScreenCover(item: $preview) { screen in
            NavigationStack { screen.body }
        }
        // Unattended D2 E2E: open the real PC surfaces without a tap.
        .fullScreenCover(item: Binding(
            get: { debugPCLinkScreen.flatMap(DebugPCLinkScreen.init(rawValue:)) },
            set: { debugPCLinkScreen = $0?.rawValue })) { screen in
            NavigationStack {
                switch screen {
                case .pairing: PCPairingPage()
                case .connected: ConnectedComputerPage()
                }
            }
        }
        #endif
        // DEV-01: the DEBUG-only in-app issue reporter (screenshot → annotate →
        // upload to the local collector). It mounts itself in its own passthrough
        // window above every sheet/cover, so this one overlay is the only wiring.
        #if DEBUG
        .overlay {
            if !OnboardingResumeStore.isAutomatedOrPreviewLaunch {
                DebugIssueReportOverlay(contextProvider: debugIssueContext)
            }
        }
        #endif
        .fullScreenCover(isPresented: Binding(
            get: {
                #if DEBUG
                if preview != nil { return false }
                #endif
                return resumeOnboarding
            },
            set: { resumeOnboarding = $0 }
        )) {
            OnboardingTestFlowView(restoringFromResume: true, isFirstRun: !OnboardingResumeStore.hasCompleted)
        }
        .fullScreenCover(isPresented: Binding(
            get: {
                #if DEBUG
                if preview != nil { return false }
                #endif
                return showFirstRunOnboarding
            },
            set: { showFirstRunOnboarding = $0 }
        )) {
            OnboardingTestFlowView(restoringFromResume: false, isFirstRun: true)
        }
        .task {
            #if DEBUG
            guard preview == nil else { return }
            #endif
            guard !resumeOnboarding,
                  !OnboardingResumeStore.hasCompleted,
                  !OnboardingResumeStore.isAutomatedOrPreviewLaunch else {
                return
            }
            if OnboardingResumeStore.hasExistingProviderKey() {
                OnboardingResumeStore.markCompleted()
                return
            }
            for await state in await TonoAccountSession.shared.states() {
                if case .signedIn = state {
                    OnboardingResumeStore.markCompleted()
                } else {
                    showFirstRunOnboarding = true
                }
                break
            }
        }
        #if DEBUG
        .task {
            // The host loads an empty transcript on boot, so the sample is
            // re-applied for a few seconds after launch.
            guard ChatModel.sampleRequested else { return }
            for _ in 0..<8 {
                ChatModel.installSampleConversationIfRequested()
                try? await Task.sleep(for: .milliseconds(700))
            }
        }
        #endif
        .trackDebugPage("native_shell")
    }

    @Environment(\.colorScheme) private var colorScheme

    @MainActor
    private func routePendingNotification() async {
        guard let url = notificationRouter.takePendingDeepLink() else { return }
        setPanelState(.chat)
        selectedTab = .bot
        await BotProductionHub.shared.connect(chat: ChatModel.shared)
        _ = BotProductionHub.shared.handleDeepLink(url)
    }

    /// The primary conversation pages (Bot and DSH) fill the screen down to the
    /// bottom safe area with no bottom tab bar. Both stay mounted so switching
    /// never drops a draft, a scroll position or a running turn.
    private func tabPages(usesSidebar: Bool, sidebarVisible: Bool, chatWidth: CGFloat,
                          bottomInset: CGFloat,
                          horizontalSafeLeading: CGFloat = 0,
                          horizontalSafeTrailing: CGFloat = 0) -> some View {
        tabPageStack(usesSidebar: usesSidebar, sidebarVisible: sidebarVisible,
                     chatWidth: chatWidth,
                     horizontalSafeLeading: horizontalSafeLeading,
                     horizontalSafeTrailing: horizontalSafeTrailing)
            .frame(maxWidth: .infinity, maxHeight: .infinity)
    }

    /// Strips UIKit's fluctuating horizontal `safeAreaInsets` inside a sliding
    /// `NavigationStack`, hard-locks the content column to the unmoving safe
    /// width (`sheetWidth - leading - trailing`), and paints the full-bleed
    /// page backdrop across `sheetWidth`.
    private func stableHorizontalSafeAreaContainer<Content: View>(
        sheetWidth: CGFloat,
        leading: CGFloat,
        trailing: CGFloat,
        @ViewBuilder content: () -> Content
    ) -> some View {
        let contentWidth = max(1, sheetWidth - leading - trailing)
        return ZStack(alignment: .topLeading) {
            HomeSpec.page.ignoresSafeArea()
            content()
                .frame(width: contentWidth)
                .frame(maxHeight: .infinity)
                .padding(.leading, leading)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
        .ignoresSafeArea(.container, edges: .horizontal)
    }

    private func tabPageStack(usesSidebar: Bool, sidebarVisible: Bool,
                              chatWidth: CGFloat,
                              horizontalSafeLeading: CGFloat,
                              horizontalSafeTrailing: CGFloat) -> some View {
        ZStack {
            tabPage(.bot) {
                NavigationStack {
                    stableHorizontalSafeAreaContainer(
                        sheetWidth: chatWidth,
                        leading: horizontalSafeLeading,
                        trailing: horizontalSafeTrailing
                    ) {
                        BotProductionPage(openDrawer: {
                            if usesSidebar {
                                withAnimation(.easeInOut(duration: 0.22)) { sidebarCollapsed.toggle() }
                            } else {
                                setPanelState(.sidebar)
                            }
                        }, onOpenSettings: { setPanelState(.settings) })
                        // One pause entry for every host-driven condition: the Bot
                        // tab is off-screen or the app is not active. The Bot page
                        // and the 大肥鱼 avatar read the same value.
                        .environment(\.botPageActive, botPageActive)
                        .environment(\.botFishPaused, !botPageActive)
                    }
                    .toolbar(.hidden, for: .navigationBar)
                    .modifier(tabRoot(.bot))
                }
            }
            tabPage(.tasks) {
                // D2: keep one ChatPage per backend alive. Both stay in the
                // hierarchy so drafts, scroll offsets and running turns never
                // cross when the drawer segment changes.
                ZStack {
                    NavigationStack {
                        stableHorizontalSafeAreaContainer(
                            sheetWidth: chatWidth,
                            leading: horizontalSafeLeading,
                            trailing: horizontalSafeTrailing
                        ) {
                            ChatPage(modelOverride: models.phoneChat,
                                     managementOverride: models.phoneManagement,
                                     openDrawer: {
                                if usesSidebar {
                                    withAnimation(.easeInOut(duration: 0.22)) { sidebarCollapsed.toggle() }
                                } else {
                                    setPanelState(.sidebar)
                                }
                            }, drawerExpanded: sidebarVisible, onOpenSettings: { setPanelState(.settings) })
                            .environment(\.chatPageVisible,
                                         selectedTab == .tasks && models.isPhoneSelected && appModel.isSceneActive)
                        }
                        .modifier(tabRoot(.tasks))
                    }
                    .opacity(models.isPhoneSelected ? 1 : 0)
                    .allowsHitTesting(models.isPhoneSelected)
                    .accessibilityHidden(!models.isPhoneSelected)

                    if let pcChat = models.pcChat {
                        NavigationStack {
                            stableHorizontalSafeAreaContainer(
                                sheetWidth: chatWidth,
                                leading: horizontalSafeLeading,
                                trailing: horizontalSafeTrailing
                            ) {
                                ChatPage(modelOverride: pcChat,
                                         managementOverride: models.pcManagement,
                                         openDrawer: {
                                             if usesSidebar {
                                                 withAnimation(.easeInOut(duration: 0.22)) { sidebarCollapsed.toggle() }
                                             } else {
                                                 setPanelState(.sidebar)
                                             }
                                         }, drawerExpanded: sidebarVisible, onOpenSettings: { setPanelState(.settings) })
                                .environment(\.chatPageVisible,
                                             selectedTab == .tasks && !models.isPhoneSelected && appModel.isSceneActive)
                            }
                            .modifier(tabRoot(.tasks))
                        }
                        .opacity(models.isPhoneSelected ? 0 : 1)
                        .allowsHitTesting(!models.isPhoneSelected)
                        .accessibilityHidden(models.isPhoneSelected)
                    } else if !models.isPhoneSelected {
                        // Same container as ChatPage above: the shell ignores
                        // the safe area for the drawer, and NavigationStack is
                        // what re-establishes it for the header. Without this
                        // the placeholder header sits under the status bar.
                        NavigationStack {
                            stableHorizontalSafeAreaContainer(
                                sheetWidth: chatWidth,
                                leading: horizontalSafeLeading,
                                trailing: horizontalSafeTrailing
                            ) {
                                PCWorkspaceChatPlaceholder(openDrawer: {
                                    if usesSidebar {
                                        withAnimation(.easeInOut(duration: 0.22)) { sidebarCollapsed.toggle() }
                                    } else {
                                        setPanelState(.sidebar)
                                    }
                                }, drawerExpanded: sidebarVisible, onOpenSettings: { setPanelState(.settings) })
                            }
                            .toolbar(.hidden, for: .navigationBar)
                        }
                    }
                }
            }
        }
    }

    /// The context one issue report carries: which screen was visible, which Bot
    /// was selected and which ADB host the phone was talking to. DEBUG-only, read
    /// at capture time so a report reflects the state the person saw.
    #if DEBUG
    private func debugIssueContext() -> DebugIssueContext {
        let panelName: String
        let screenName: String
        switch panelState {
        case .sidebar:
            panelName = "sidebar"
            screenName = selectedTab == .bot ? "bot.drawer" : "dsh.drawer"
        case .chat:
            panelName = "chat"
            if selectedTab == .bot {
                screenName = "bot.chat"
            } else {
                screenName = models.isPhoneSelected ? "dsh.phone.chat" : "dsh.pc.chat"
            }
        case .settings:
            panelName = meSubpageActive ? "settings.subpage" : "settings"
            screenName = meSubpageActive ? "settings.subpage" : "settings"
        }

        let hub = BotProductionHub.shared
        let activeBot: String = {
            guard let selectedID = hub.roster?.selectedBotID else { return "" }
            if let entry = hub.roster?.entries.first(where: { $0.id == selectedID }),
               !entry.name.isEmpty {
                return "\(entry.name) (\(selectedID))"
            }
            return selectedID
        }()

        let savedADB = ADBSettings.shared.load()
        let trimmedHost = savedADB.host.trimmingCharacters(in: .whitespacesAndNewlines)
        let adbEndpoint: String
        if !trimmedHost.isEmpty {
            adbEndpoint = "\(trimmedHost):\(savedADB.port)"
        } else if let last = TVDeviceDirectory.shared.lastEndpoint() {
            adbEndpoint = "\(last.host):\(last.port)"
        } else {
            adbEndpoint = ""
        }

        return DebugIssueContext(
            screen: screenName,
            activeBot: activeBot,
            panelState: panelName,
            adbEndpoint: adbEndpoint
        )
    }
    #endif

    private func tabRoot(_ tab: HomeTab) -> TabRootTracker {
        TabRootTracker(tab: tab, selectedTab: selectedTab, pushedTabs: $pushedTabs)
    }

    private func tabPage<Content: View>(_ tab: HomeTab, @ViewBuilder content: () -> Content) -> some View {
        let selected = selectedTab == tab
        return content()
            .opacity(selected ? 1 : 0)
            .allowsHitTesting(selected)
            .accessibilityHidden(!selected)
    }

    /// Left recessed under-layer (Bot roster or DSH session list) revealed by
    /// translating the elevated chat sheet right by `sidebarMaxX`.
    @ViewBuilder
    private func sidebarUnderLayer(panelOpen: Binding<Bool>, topInset: CGFloat,
                                   bottomInset: CGFloat, screenWidth: CGFloat,
                                   trailingSafeInset: CGFloat,
                                   parallaxOffset: CGFloat, veilOpacity: Double,
                                   interactive: Bool) -> some View {
        ZStack {
            Group {
                if selectedTab == .bot {
                    BotDrawerHost(isOpen: panelOpen,
                                  topInset: topInset,
                                  bottomInset: bottomInset,
                                  isPersistent: false,
                                  width: screenWidth,
                                  fullScreen: true,
                                  trailingSafeInset: trailingSafeInset,
                                  recessed: true)
                } else {
                    SessionsDrawerPanel(isOpen: panelOpen,
                                        topInset: topInset,
                                        bottomInset: bottomInset,
                                        isPersistent: false,
                                        width: screenWidth,
                                        fullScreen: true,
                                        trailingSafeInset: trailingSafeInset,
                                        recessed: true)
                }
            }
            .offset(x: parallaxOffset)

            HomeSpec.underLayerVeil
                .opacity(veilOpacity)
                .allowsHitTesting(false)
        }
        .frame(width: screenWidth)
        .frame(maxHeight: .infinity)
        .allowsHitTesting(interactive)
        .accessibilityHidden(!interactive)
        .environment(\.botPageActive, botPageActive)
        .environment(\.botFishPaused, !botPageActive)
    }

    /// Right recessed under-layer ("我的 / 设置") revealed by translating the
    /// elevated chat sheet left by `settingsMaxX`. Level-2 pushed pages slide
    /// the peek strip fully off-screen for 100% width.
    private func settingsUnderLayer(screenWidth: CGFloat, leadingSafeInset: CGFloat,
                                    bottomInset: CGFloat,
                                    parallaxOffset: CGFloat,
                                    veilOpacity: Double, interactive: Bool) -> some View {
        ZStack {
            NavigationStack(path: $meNavPath) {
                SettingsPage(
                    mode: .tab,
                    onOpenSession: {
                        selectedTab = .tasks
                        setPanelState(.chat)
                    },
                    leadingSafeInset: leadingSafeInset,
                    bottomSafeInset: bottomInset,
                    isUnderLayer: true,
                    topInset: 0
                )
                .environment(\.settingsRouteOpener, SettingsRouteOpener { meNavPath.append($0) })
            }
            .offset(x: parallaxOffset)

            HomeSpec.underLayerVeil
                .opacity(veilOpacity)
                .allowsHitTesting(false)
        }
        .frame(width: screenWidth)
        .frame(maxHeight: .infinity)
        .allowsHitTesting(interactive)
        .accessibilityHidden(!interactive)
    }

    /// Mini centered native Liquid Glass (iOS 26+) / frosted-glass pill
    /// (`Bot | DSH`, 182×44pt) above the Home Indicator that rises 1:1 with
    /// the left sidebar reveal.
    @ViewBuilder
    private func shellWorkspaceTabBar() -> some View {
        let barRow = HStack(spacing: 4) {
            shellTabBarButton(tab: .bot, title: "Bot", identifier: "settings.tab.bot")
            shellTabBarButton(tab: .tasks, title: "DSH", identifier: "settings.tab.dsh")
        }
        .padding(4)
        .frame(width: HomeSpec.shellFloatingBarWidth, height: HomeSpec.shellFloatingBarHeight)

        if #available(iOS 26.0, *) {
            GlassEffectContainer(spacing: 4) {
                barRow
                    .glassEffect(.regular.interactive(), in: .capsule)
            }
        } else {
            let glassRim = LinearGradient(
                colors: colorScheme == .dark
                    ? [Color.white.opacity(0.24), Color.white.opacity(0.08)]
                    : [Color.white.opacity(0.88), Color.black.opacity(0.08)],
                startPoint: .top,
                endPoint: .bottom
            )
            barRow
                .background {
                    Capsule()
                        .fill(.ultraThinMaterial)
                        .overlay(
                            Capsule()
                                .fill(colorScheme == .dark
                                      ? Color.white.opacity(0.05)
                                      : Color.white.opacity(0.36))
                        )
                        .shadow(color: Color.black.opacity(colorScheme == .dark ? 0.42 : 0.10),
                                radius: 20, x: 0, y: 8)
                }
                .overlay {
                    Capsule()
                        .strokeBorder(glassRim, lineWidth: 0.85)
                        .allowsHitTesting(false)
                }
        }
    }

    private func shellTabBarButton(tab: HomeTab, title: String, identifier: String) -> some View {
        let selected = selectedTab == tab
        return Button {
            handleWorkspaceTabTap(tab)
        } label: {
            HStack(spacing: 5) {
                Group {
                    if tab == .bot {
                        FishGlyph(filled: selected)
                            .frame(width: 18, height: 18)
                    } else {
                        Image("DeepSeekLogo")
                            .renderingMode(.template)
                            .resizable()
                            .scaledToFit()
                            .frame(width: 16, height: 16)
                    }
                }
                .frame(width: 19, height: 19)
                Text(title)
                    .font(.system(size: 14, weight: selected ? .semibold : .medium))
                    .lineLimit(1)
            }
            .foregroundStyle(selected ? HomeSpec.textPrimary : HomeSpec.textSecondary)
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .background {
                if selected {
                    if #available(iOS 26.0, *) {
                        Capsule()
                            .fill(colorScheme == .dark ? Color.white.opacity(0.14) : Color.black.opacity(0.06))
                            .glassEffect(.regular, in: .capsule)
                            .glassEffectID("workspaceTabPill", in: workspaceTabNamespace)
                            .matchedGeometryEffect(id: "workspaceTabPill", in: workspaceTabNamespace)
                    } else {
                        Capsule()
                            .fill(colorScheme == .dark ? Color.white.opacity(0.14) : Color.black.opacity(0.065))
                            .matchedGeometryEffect(id: "workspaceTabPill", in: workspaceTabNamespace)
                    }
                }
            }
            .contentShape(Capsule())
        }
        .buttonStyle(.plain)
        .hoverEffectDisabled()
        .accessibilityLabel(title)
        .accessibilityAddTraits(selected ? [.isSelected, .isButton] : .isButton)
        .accessibilityIdentifier(identifier)
    }

    private func handleWorkspaceTabTap(_ tab: HomeTab) {
        UIImpactFeedbackGenerator(style: .light).impactOccurred()
        if panelState == .sidebar {
            if selectedTab == tab {
                setPanelState(.chat)
            } else {
                withAnimation(.spring(response: 0.34, dampingFraction: 0.78)) {
                    selectedTab = tab
                }
            }
        } else {
            withAnimation(.spring(response: 0.34, dampingFraction: 0.78)) {
                selectedTab = tab
            }
            setPanelState(.chat)
        }
    }

    /// Clean tap/drag return shield over the peeking chat edge (no vertical grabber).
    private func chatPeekShield(progress: CGFloat, handleOnLeadingEdge: Bool,
                                interactive: Bool, sidebarMaxX: CGFloat,
                                settingsMaxX: CGFloat) -> some View {
        HomeSpec.chatPeekDim
            .opacity(progress)
            .contentShape(Rectangle())
        .allowsHitTesting(interactive)
        .onTapGesture {
            if interactive { setPanelState(.chat) }
        }
        .highPriorityGesture(
            shellHorizontalDrag(sidebarMaxX: sidebarMaxX, settingsMaxX: settingsMaxX,
                                currentBaseX: handleOnLeadingEdge ? sidebarMaxX : -settingsMaxX),
            including: interactive ? .all : .subviews
        )
        .accessibilityLabel(NativeText("返回对话", "Back to chat"))
        .accessibilityAddTraits(.isButton)
        .accessibilityHidden(!interactive)
        .accessibilityIdentifier("shell.peek.return")
    }

    /// Wide-screen persistent left sidebar beside the conversation column.
    @ViewBuilder
    private func drawerPanel(panelOpen: Binding<Bool>, topInset: CGFloat,
                             bottomInset: CGFloat, panelWidth: CGFloat,
                             usesSidebar: Bool, sidebarVisible: Bool) -> some View {
        Group {
            if selectedTab == .bot {
                BotDrawerHost(isOpen: panelOpen,
                              topInset: topInset,
                              bottomInset: bottomInset,
                              isPersistent: true,
                              width: panelWidth,
                              fullScreen: false)
            } else {
                SessionsDrawerPanel(isOpen: panelOpen,
                                    topInset: topInset,
                                    bottomInset: bottomInset,
                                    isPersistent: true,
                                    width: panelWidth,
                                    fullScreen: false)
            }
        }
        .offset(x: sidebarVisible ? 0 : -panelWidth)
        .allowsHitTesting(sidebarVisible)
        .accessibilityHidden(!sidebarVisible)
        .environment(\.botPageActive, botPageActive)
        .environment(\.botFishPaused, !botPageActive)
    }

    /// The one value behind the Bot page's pause: the tab is selected and the
    /// scene is active. `AppModel.isSceneActive` is updated by the app entry's
    /// single scene-phase observer, never by a view.
    private var botPageActive: Bool {
        selectedTab == .bot && appModel.isSceneActive
    }

    private func setPanelState(_ next: ShellPanelState, animationOverride: Animation? = nil) {
        hideUnderLayerTask?.cancel()
        if next != .chat {
            UIApplication.shared.sendAction(#selector(UIResponder.resignFirstResponder),
                                            to: nil, from: nil, for: nil)
            lastRevealedSide = next
        } else {
            if panelState != .chat {
                lastRevealedSide = panelState
            }
            meNavPath = NavigationPath()
            meSubpageActive = false
        }
        let animation = animationOverride ?? (next == .chat ? Self.closeAnimation : Self.openAnimation)
        withAnimation(animation) {
            isDraggingShell = false
            dragTranslation = 0
            dragAxisHorizontal = nil
            panelState = next
        }
        if next == .chat {
            hideUnderLayerTask = Task { @MainActor in
                try? await Task.sleep(for: .milliseconds(300))
                guard !Task.isCancelled, panelState == .chat, !isDraggingShell else { return }
                lastRevealedSide = .chat
            }
        }
    }

    /// 1:1 horizontal drag gesture with strict horizontal dominance locking so
    /// vertical message/list scrolling and composer interactions stay untouched.
    private func shellHorizontalDrag(sidebarMaxX: CGFloat, settingsMaxX: CGFloat,
                                     currentBaseX: CGFloat) -> some Gesture {
        DragGesture(minimumDistance: 12, coordinateSpace: .global)
            .onChanged { value in
                let tx = value.translation.width
                let ty = value.translation.height
                if dragAxisHorizontal == nil {
                    guard abs(tx) >= 12 || abs(ty) >= 12 else { return }
                    let isHorizontal = abs(tx) > abs(ty) * 1.25
                    guard isHorizontal else {
                        dragAxisHorizontal = false
                        return
                    }
                    // When already open, only capture reverse drags so horizontal
                    // swipe actions or edge gestures in the wrong direction stay free.
                    if panelState == .sidebar && tx > 0 {
                        dragAxisHorizontal = false
                        return
                    }
                    if panelState == .settings && tx < 0 {
                        dragAxisHorizontal = false
                        return
                    }
                    dragAxisHorizontal = true
                    hideUnderLayerTask?.cancel()
                    dragStartBaseX = currentBaseX
                    isDraggingShell = true
                    UIApplication.shared.sendAction(#selector(UIResponder.resignFirstResponder),
                                                    to: nil, from: nil, for: nil)
                }
                guard dragAxisHorizontal == true else { return }
                dragTranslation = tx
            }
            .onEnded { value in
                let wasDragging = isDraggingShell && dragAxisHorizontal == true
                dragAxisHorizontal = nil
                guard wasDragging else { return }
                let current = min(sidebarMaxX, max(-settingsMaxX, dragStartBaseX + value.translation.width))
                let predicted = min(sidebarMaxX, max(-settingsMaxX, dragStartBaseX + value.predictedEndTranslation.width))
                let projected = current + (predicted - current) * 0.45

                let target: ShellPanelState
                switch panelState {
                case .chat:
                    if projected > sidebarMaxX * 0.36 { target = .sidebar }
                    else if projected < -settingsMaxX * 0.36 { target = .settings }
                    else { target = .chat }
                case .sidebar:
                    target = projected > sidebarMaxX * 0.64 ? .sidebar : .chat
                case .settings:
                    target = projected < -settingsMaxX * 0.64 ? .settings : .chat
                }
                let targetX: CGFloat
                let travelSpan: CGFloat
                switch target {
                case .sidebar:
                    targetX = sidebarMaxX
                    travelSpan = sidebarMaxX
                case .settings:
                    targetX = -settingsMaxX
                    travelSpan = settingsMaxX
                case .chat:
                    targetX = 0
                    travelSpan = current >= 0 ? sidebarMaxX : settingsMaxX
                }
                let remaining = abs(targetX - current)
                let velocity = abs(value.velocity.width)
                let speedFactor = min(1.0, velocity / 1400.0)
                let distanceFactor = min(1.0, remaining / max(1, travelSpan))
                let settleDuration = max(0.18, min(0.28, 0.18 + 0.10 * distanceFactor * (1.0 - 0.65 * speedFactor)))
                setPanelState(target, animationOverride: .spring(duration: settleDuration, bounce: 0))
            }
    }
}

/// 抽屉面板本体:手机端位于下沉底层(右侧留 68pt 安全留白),宽屏侧边栏保持 320。
struct SessionsDrawerPanel: View {
    @Binding var isOpen: Bool
    var topInset: CGFloat
    var bottomInset: CGFloat = 0
    var isPersistent = false
    var width: CGFloat = 320
    var fullScreen = false
    var trailingSafeInset: CGFloat = 0
    var recessed = false

    var body: some View {
        HomeDrawer(isOpen: $isOpen, topInset: topInset, bottomInset: bottomInset,
                   isPersistent: isPersistent, trailingSafeInset: trailingSafeInset,
                   recessed: recessed)
            .frame(width: width)
            .frame(maxHeight: .infinity)
            .background(recessed ? HomeSpec.recessedPage : HomeSpec.page)
            .clipShape(UnevenRoundedRectangle(topLeadingRadius: 0, bottomLeadingRadius: 0,
                                              bottomTrailingRadius: (isPersistent || fullScreen) ? 0 : 22,
                                              topTrailingRadius: (isPersistent || fullScreen) ? 0 : 22,
                                              style: .continuous))

            // 读屏:整页设成模态,焦点进面板。三条退路并存——点遮罩、面板左滑、
            // 转子里的「关闭会话列表」;两指手势(escape)也留着。
            .accessibilityElement(children: .contain)
            .accessibilityLabel("会话列表")
            .accessibilityAddTraits(isPersistent ? [] : .isModal)
            .accessibilityAction(.escape) { close() }
            .accessibilityAction(named: Text("关闭会话列表")) { close() }
            // 这句会念出来,也让这条退路在无障碍树里查得到:自定义动作本身不进 describe-ui。
            .accessibilityHint(isPersistent ? "" : "两指画 Z 或从转子里选「关闭会话列表」都能收回。")
            .trackDebugPage("native_sessions_drawer_panel")
    }

    private func close() {
        withAnimation(.easeInOut(duration: 0.22)) { isOpen = false }
    }
}

/// The folder list remains a separate page, and each folder opens its files.
struct WorkspaceFoldersPage: View {
    @State private var management = DSHManagementModel.shared
    @State private var showingNewWorkspace = false
    @State private var newWorkspaceName = ""

    var body: some View {
        List {
            ForEach(management.workspaces) { workspace in
                NavigationLink {
                    // The file list is rooted at the materialized workspace;
                    // a folder's absolute host path is not a relative prefix.
                    FilesPage()
                } label: {
                    HStack(spacing: 12) {
                        Text(Self.displayName(workspace))
                            .font(.system(size: HomeSpec.bodySize))
                            .foregroundStyle(.primary)
                        Spacer(minLength: 12)
                        Text(workspace.sessionIDs.count == 1
                             ? "1 个会话"
                             : "\(workspace.sessionIDs.count) 个会话")
                            .font(.system(size: 15))
                            .foregroundStyle(ChatPage.inkSecondary)
                    }
                    .frame(minHeight: 44)
                }
            }
            if management.workspaces.isEmpty {
                VStack(spacing: 8) {
                    Text("还没有工作文件夹")
                        .font(.system(size: HomeSpec.bodySize, weight: .semibold))
                    Text("会话把生成的文件放在文件夹里。新建一个文件夹给它用。")
                        .font(.system(size: 13))
                        .foregroundStyle(ChatPage.inkSecondary)
                        .multilineTextAlignment(.center)
                    Button("添加工作文件夹") {
                        showingNewWorkspace = true
                    }
                    .buttonStyle(HomePrimaryButtonStyle())
                    .contentShape(Capsule())
                    .padding(.horizontal, 16)
                    .padding(.top, 8)
                }
                .frame(maxWidth: .infinity)
                .padding(.vertical, 24)
                .listRowInsets(EdgeInsets())
                .listRowSeparator(.hidden)
            }
        }
        .homeGroupedList()
        .navigationTitle("工作文件夹")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .primaryAction) {
                Button { showingNewWorkspace = true } label: {
                    Image(systemName: "plus")
                }
                .accessibilityLabel("添加")
            }
        }
        .alert("新建工作文件夹", isPresented: $showingNewWorkspace) {
            TextField("名字", text: $newWorkspaceName)
                .textInputAutocapitalization(.never).autocorrectionDisabled()
            Button("取消", role: .cancel) { newWorkspaceName = "" }
            Button("创建") {
                let name = newWorkspaceName
                newWorkspaceName = ""
                Task { _ = await management.createWorkspaceFolder(named: name) }
            }
        } message: {
            // A picked host folder cannot be registered (the Worker stats the
            // VFS); this creates the folder there first.
            Text("会在 DSH 工作区里新建同名文件夹并登记为工作文件夹。")
        }
        .homeGroupedList()
        .trackDebugPage("native_workspace_folders_page")
    }

    /// 自带的那个文件夹叫「默认文件夹」,用户自己建的按原名显示。
    static func displayName(_ workspace: ManagedWorkspace) -> String {
        let raw = workspace.title
        if DrawerTitles.isDefaultWorkspace(raw) { return DrawerTitles.defaultFolderName }
        return raw
    }
}

/// One row in the drawer's bottom group: 17pt label, optional secondary count,
/// 48pt tall, chevron on the right.
struct DrawerRow: View {
    let title: String
    let systemImage: String
    var badge: String? = nil
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            HStack(spacing: 10) {
                Image(systemName: systemImage)
                    .font(.system(size: 18))
                    .frame(width: 22)
                Text(title).font(.system(size: HomeSpec.bodySize))
                Spacer()
                if let badge {
                    Text(badge).font(.system(size: 13)).foregroundStyle(.secondary)
                }
                Image(systemName: "chevron.right")
                    .font(.system(size: 12, weight: .semibold))
                    .foregroundStyle(.tertiary)
            }
            .padding(.horizontal, NativeHeaderStyle.horizontalInset)
            .frame(height: 48)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }
}

/// The egress allow list: one address per row, edited through an add dialog and
/// a long-press delete menu. The allow-all switch takes the whole list out of
/// play without hiding it — the rows stay readable and a line in the header says
/// they are not in use.
struct EgressAllowListPage: View {
    @State private var model = ChatModel.shared
    /// 名单本身。开关打开时它只是暂存:回来的时候照原样还给用户。
    @State private var list = ""
    @State private var adding = false
    @State private var draft = ""
    @State private var addProblem: String?
    @State private var toast: String?
    @State private var toastTask: Task<Void, Never>?

    private static let stashKey = "phoneDSH.egressListBeforeAllowAll"

    private var allowAll: Bool {
        model.egressAllow.trimmingCharacters(in: .whitespacesAndNewlines) == ChatSettings.allowAllEgress
    }

    private var hosts: [String] {
        Self.parse(list)
    }

    var body: some View {
        List {
            Section {
                Toggle("允许连任何网站", isOn: allowAllBinding)
                    .frame(minHeight: 48)
            }

            Section {
                if hosts.isEmpty {
                    Text(allowAll ? "现在全部能连。" : "还没有地址,现在连不出去。")
                        .foregroundStyle(SessionsPage.ink)
                        .frame(minHeight: 48)
                    Button {
                        restoreDefaults()
                    } label: {
                        Text("恢复成默认的")
                            .foregroundStyle(ChatPage.accent)
                            .frame(minHeight: 48, alignment: .leading)
                    }
                } else {
                    ForEach(hosts, id: \.self) { host in
                        Text(host)
                            .frame(minHeight: 48)
                            .contentShape(Rectangle())
                            .contextMenu {
                                // 开关开着也留这条:名单里有一张过期的地址,
                                // 用户想清掉的正是它,不能逼他先去关开关。
                                Button("删除这个地址", role: .destructive) {
                                    delete(host)
                                }
                            }
                    }
                }
                // 空名单也能加:只给「恢复成默认的」,用户就没法只加自己要的那一条。
                if !allowAll {
                    Button {
                        draft = ""
                        addProblem = nil
                        adding = true
                    } label: {
                        HStack(spacing: 8) {
                            Image(systemName: "plus")
                                .font(.system(size: 16, weight: .semibold))
                            Text("添加地址")
                        }
                        .foregroundStyle(ChatPage.accent)
                        .frame(minHeight: 48, alignment: .leading)
                    }
                }
            } header: {
                HStack(spacing: 8) {
                    Text("地址")
                    Spacer(minLength: 8)
                    if allowAll {
                        Text("现在不起作用")
                            .font(.system(size: 13))
                            .textCase(nil)
                            .foregroundStyle(SessionsPage.ink)
                    } else if !hosts.isEmpty {
                        Text("\(hosts.count) 个地址")
                            .font(.system(size: 13))
                            .textCase(nil)
                            .foregroundStyle(SessionsPage.ink)
                    }
                }
            }
        }
        .homeGroupedList()
        .navigationTitle("网络访问")
        .navigationBarTitleDisplayMode(.inline)
        .task { load() }
        .overlay(alignment: .top) {
            // 名单顶上那一行:滚到哪儿都看得见,两秒自己走。
            if let toast {
                HStack(spacing: 0) {
                    Text(toast)
                        .font(.system(size: 13))
                        .foregroundStyle(SessionsPage.ink)
                        .padding(.leading, 12)
                        .padding(.trailing, 14)
                        .frame(height: 28)
                        .background(
                            RoundedRectangle(cornerRadius: 12, style: .continuous)
                                .fill(HomeSpec.userBubble)
                        )
                    Spacer(minLength: 0)
                }
                .padding(.leading, 16)
                .padding(.top, 8)
                .transition(.opacity)
            }
        }
        .overlay {
            if adding {
                addDialog
            }
        }
        .onDisappear { stash() }
        .trackDebugPage("native_egress_allow_list_page")
    }

    // MARK: - 开关

    private var allowAllBinding: Binding<Bool> {
        Binding(
            get: { allowAll },
            set: { on in
                if on {
                    // 先把当前名单留住,关掉开关时原样还回来。
                    stash()
                    ChatSettings.egressAllow = ChatSettings.allowAllEgress
                    model.egressAllow = ChatSettings.egressAllow
                } else {
                    let saved = Self.parse(UserDefaults.standard.string(forKey: Self.stashKey) ?? "")
                    list = Self.join(saved.isEmpty ? Self.parse(ChatSettings.defaultEgressAllow) : saved)
                    // 关开关这一下必须真的写回去:那个 " * " 就是「全部允许」本身。
                    stash()
                    writeStored()
                }
            }
        )
    }

    // MARK: - 名单

    private func load() {
        if allowAll {
            let saved = UserDefaults.standard.string(forKey: Self.stashKey) ?? ""
            list = Self.join(Self.parse(saved.isEmpty ? ChatSettings.defaultEgressAllow : saved))
        } else {
            list = Self.join(Self.parse(ChatSettings.egressAllow))
        }
    }

    /// 名单变了:先留住,再决定要不要写进配置。
    /// 开关打开时那不是「生效的名单」,只留档,等开关关掉才写回去。
    private func persist() {
        stash()
        guard !allowAll else { return }
        writeStored()
    }

    private func writeStored() {
        ChatSettings.egressAllow = list
        model.egressAllow = list
    }

    private func stash() {
        UserDefaults.standard.set(list, forKey: Self.stashKey)
    }

    private func restoreDefaults() {
        list = Self.join(Self.parse(ChatSettings.defaultEgressAllow))
        stash()
        writeStored()
        show("已恢复成默认的那些地址。")
    }

    private func delete(_ host: String) {
        list = Self.join(hosts.filter { $0 != host })
        persist()
        show("已删掉。它现在连不上了。")
    }

    private func show(_ text: String) {
        toastTask?.cancel()
        toast = text
        toastTask = Task {
            try? await Task.sleep(for: .seconds(2))
            guard !Task.isCancelled else { return }
            toast = nil
        }
    }

    // MARK: - 添加

    private var addDialog: some View {
        ZStack {
            Color.black.opacity(0.12)
                .ignoresSafeArea()
                .onTapGesture { adding = false }
            VStack(alignment: .leading, spacing: 12) {
                Text("添加地址")
                    .font(.system(size: HomeSpec.bodySize, weight: .semibold))
                TextField("只写域名,不用写 http://", text: $draft)
                    .keyboardType(.URL)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    .frame(minHeight: 44)
                    .onChange(of: draft) { _, _ in addProblem = nil }
                if let addProblem {
                    Text(addProblem)
                        .font(.system(size: 13))
                        .foregroundStyle(ChatPage.danger)
                }
                HStack(spacing: 12) {
                    Button("取消") { adding = false }
                        .frame(maxWidth: .infinity, minHeight: 44)
                        .foregroundStyle(SessionsPage.ink)
                    Button("添加") { submitDraft() }
                        .frame(maxWidth: .infinity, minHeight: 44)
                        .foregroundStyle(ChatPage.accent)
                        .disabled(Self.trim(draft).isEmpty)
                }
                .font(.system(size: HomeSpec.bodySize))
            }
            .padding(20)
            .frame(maxWidth: 300)
            .background(
                RoundedRectangle(cornerRadius: 14, style: .continuous)
                    .fill(Color.white)
                    .shadow(color: .black.opacity(0.12), radius: 16, y: 6)
            )
            .padding(.horizontal, 32)
        }
    }

    private func submitDraft() {
        let value = Self.trim(draft).lowercased()
        // 带 http:// 的、带路径的、带空格的,整条判错——这一页只要域名。
        let looksLikeHost = value.contains(".")
            && !value.contains("/")
            && !value.contains(":")
            && !value.contains(" ")
            && !value.contains("@")
        guard looksLikeHost else {
            addProblem = "只写域名,例如 api.deepseek.com。"
            return
        }
        guard !hosts.contains(value) else {
            adding = false
            return
        }
        list = Self.join(hosts + [value])
        persist()
        adding = false
    }

    // MARK: - 字符串

    private static func trim(_ value: String) -> String {
        value.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    private static func parse(_ raw: String) -> [String] {
        raw.split(separator: ",")
            .map { trim(String($0)).lowercased() }
            .filter { !$0.isEmpty && $0 != ChatSettings.allowAllEgress }
    }

    private static func join(_ hosts: [String]) -> String {
        hosts.joined(separator: ", ")
    }
}

#if DEBUG
/// Debug-only screen router: one launch argument, one screen. Names are the
/// same ones used in docs/screen-inventory.md.
/// Unattended D2 screens, opened by `PDSH_PCLINK_SCREEN`.
enum DebugPCLinkScreen: String, Identifiable, CaseIterable {
    case pairing
    case connected
    var id: String { rawValue }
}

enum PreviewScreen: String, Identifiable, CaseIterable {
    case settings
    case settingsModel = "settings.model"
    case settingsModelAdd = "settings.model.add"
    case settingsSearch = "settings.search"
    case settingsNetwork = "settings.network"
    case settingsPlugins = "settings.plugins"
    case settingsPermissions = "settings.permissions"
    case settingsPermissionsTab = "settings.permissions.tab"
    case settingsAbout = "settings.about"
    case settingsADB = "settings.adb"
    case settingsRuntime = "settings.runtime"
    case filesPreviewText = "files.preview.text"
    case filesPreviewMarkdown = "files.preview.markdown"
    case filesPreviewHTML = "files.preview.html"
    case filesPreviewChat = "files.preview.chat"
    case filesPreviewFiles = "files.preview.files"
    case filesPreviewLong = "files.preview.long"
    case filesPreviewPDF = "files.preview.pdf"
    case filesPreviewImage = "files.preview.image"
    case filesPreviewOffice = "files.preview.office"
    case filesPreviewAudio = "files.preview.audio"
    case filesPreview3D = "files.preview.3d"
    case sessions
    case sessionsSchedules = "sessions.schedules"
    case workspace
    case workspaceFiles = "workspace.files"
    case configuration
    case bleDevices = "ble.devices"
    case bleDevicesClosing = "ble.devices.closing"
    case bleDevicesQuarantined = "ble.devices.quarantined"
    case chatAssistant = "chat.assistant"
    case chatOfficial = "chat.official"
    case chatFailed = "chat.failed"
    case chatQueued = "chat.queued"
    case chatPermission = "chat.permission"
    case chatQuestion = "chat.question"
    case sessionsMany = "sessions.many"
    case sessionsEmpty = "sessions.empty"
    case sessionsNothing = "sessions.nothing"
    case sessionsUngrouped = "sessions.ungrouped"
    case sessionsError = "sessions.error"
    case chatLong = "chat.long"
    case chatDraft = "chat.draft"
    case codeBlock = "code.block"

    var id: String { rawValue }

    static var requested: PreviewScreen? {
        let arguments = ProcessInfo.processInfo.arguments
        guard let index = arguments.firstIndex(of: "-uiPreview"),
              arguments.count > index + 1 else { return nil }
        let value = arguments[index + 1]
        guard value != "sample" else { return nil }
        return PreviewScreen(rawValue: value)
    }

    @MainActor
    @ViewBuilder
    var body: some View {
        switch self {
        case .settings: SettingsPage()
        case .settingsModel: ModelProviderSettingsPage()
        case .settingsModelAdd:
            ModelProviderEditorPage(profile: ProviderProfile(id: "", displayName: "", baseURL: "https://api.deepseek.com/v1", model: "deepseek-flash"), isNew: true, onSaved: { _ in })
        case .settingsSearch: WebSearchSettingsPage()
        case .settingsNetwork: EgressAllowListPage()
        case .settingsPlugins: NativeConfigurationPage()
        case .settingsPermissions: PhonePermissionsPage(preview: true)
        case .settingsPermissionsTab: SettingsPage(initialTab: .permissions)
        case .settingsAbout: SettingsAboutPage()
        case .settingsADB: NavigationStack { AndroidADBSettingsPage() }
        case .settingsRuntime: RuntimeDetailsPage(model: ChatModel.shared)
        case .filesPreviewText:
            PreviewDebugRoute(path: "preview-fixtures/notes.txt",
                              text: "第一行：预览已经可以直接从会话打开。\n第二行：长文本会分页加载，不再只显示 200 行。\n第三行：关闭一次就能回到来源。\n")
        case .filesPreviewMarkdown:
            PreviewDebugRoute(path: "preview-fixtures/notes.md",
                              text: "# 预览验收\n\n这是 Markdown 预览。\n\n- 直接打开，不经过文件列表\n- 深色模式可读\n\n```swift\nlet preview = true\n```\n")
        case .filesPreviewHTML:
            PreviewDebugRoute(path: "preview-fixtures/page.html",
                              text: "<!doctype html><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"><style>body{font:16px -apple-system;padding:24px;background:#fff;color:#111}h1{font-size:28px}</style><h1>HTML 预览</h1><p id=\"s\">JavaScript 未运行。</p><script>document.getElementById('s').textContent='JavaScript 已运行 · '+(1+1);</script>")
        case .filesPreviewChat:
            PreviewDebugChat(path: "preview-fixtures/notes.txt")
        case .filesPreviewFiles:
            PreviewDebugFiles(path: "preview-fixtures/notes.md")
        case .filesPreviewLong:
            PreviewDebugLong(path: "preview-fixtures/long.log")
        case .filesPreviewPDF:
            PreviewDebugPDF(path: "preview-fixtures/sample.pdf")
        case .filesPreviewImage:
            PreviewDebugImage(path: "preview-fixtures/sample.png")
        case .filesPreviewOffice:
            PreviewDebugOffice(path: "preview-fixtures/sample.rtf")
        case .filesPreviewAudio:
            PreviewDebugAudio(path: "preview-fixtures/sample.wav")
        case .filesPreview3D:
            PreviewDebug3D(path: "preview-fixtures/cube.glb")
        case .sessions: SessionsPage(onSelect: {})
        case .sessionsSchedules: NativeAutomationPage()
        case .workspace: WorkspaceFoldersPage()
        case .workspaceFiles: FilesPage()
        case .configuration: PDSHShellPage()
        // Isolated simulated BLE page for the BluetoothDevicesPage XCUI tests.
        // The real page and store run; only the radio callbacks are scripted.
        case .bleDevices: BLEDevicesPreviewHarness(scenario: .connected)
        case .bleDevicesClosing: BLEDevicesPreviewHarness(scenario: .closing)
        case .bleDevicesQuarantined: BLEDevicesPreviewHarness(scenario: .quarantined)
        case .chatAssistant: ChatPage(previewItems: PreviewChatItems.assistant)
        case .chatOfficial: ChatPage(previewItems: PreviewChatItems.official)
        case .chatFailed: ChatPage(previewItems: PreviewChatItems.failed)
        case .chatQueued: ChatPage(previewItems: PreviewChatItems.queued)
        case .chatQuestion: ChatPage(previewItems: PreviewChatItems.assistant)
        case .sessionsMany:
            DrawerPreview(sessionCount: 40)
        case .sessionsEmpty:
            DrawerPreview(sessionCount: 0)
        case .sessionsUngrouped:
            // 只有不归属文件夹的会话:大空态一个字都不该出现。
            DrawerPreview(sessionCount: 3, workspaceCount: 0)
        case .sessionsError:
            // 读不到会话:一行报错 + 行尾重试,恢复后整行消失。
            DrawerPreview(sessionCount: 2, workspaceCount: 1, forcedError: "读不到会话")
        case .sessionsNothing:
            // 真·全空:一个会话、一个工作文件夹都没有,验空态离新建行 24。
            DrawerPreview(sessionCount: 0, workspaceCount: 0)
        case .chatLong:
            ChatPage(previewItems: PreviewChatItems.longThread, previewDraft: PreviewChatItems.draft5000)
        case .chatDraft:
            // 空对话 + 超长草稿:只看输入框长什么样,不被同文本的气泡干扰。
            ChatPage(previewItems: [], previewDraft: PreviewChatItems.draft5000)
        case .chatPermission:
            // 权限卡单独一屏,拿真数据前也能验收文案与两个按钮。
            VStack(alignment: .leading, spacing: 0) {
                Color.white
                PermissionCardView(permission: ChatPermission(id: "p-perm",
                                                              tool: "write_file",
                                                              summary: "",
                                                              arguments: ["path": "notes/todo.md"]))
                PermissionCardView(permission: ChatPermission(id: "p-perm2",
                                                              tool: "run_command",
                                                              summary: "",
                                                              arguments: ["command": "swift build"]))
                    .background(Color.white)
                Color.white
            }
            .background(Color.white)
        case .codeBlock:
            ScrollView {
                DSSCodeBlock(source: PreviewChatItems.longCode, language: "swift")
                    .padding(.horizontal, 16)
                    .padding(.top, 40)
            }
        }
    }
}

/// 抽屉的预览外壳:宽 320、白底,里面就是真正的 SessionsPage。
/// 只给验收用,数据由 `installPreviewData` 造假,不碰宿主。
struct DrawerPreview: View {
    let sessionCount: Int
    var workspaceCount: Int = 2
    var forcedError: String? = nil
    let management = DSHManagementModel.shared

    var body: some View {
        VStack(spacing: 0) {
            SessionsPage(onSelect: {})
        }
        .frame(width: 320)
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
        .background(Color.white)
        .task {
            management.installPreviewData(sessionCount: sessionCount, workspaceCount: workspaceCount)
            if let forcedError { management.installPreviewError(forcedError) }
        }
    }
}

#endif

/// The About page is used by production settings in every build configuration.
struct SettingsAboutPage: View {
    var body: some View {
        List {
            Section {
                VStack(spacing: 8) {
                    Image("LogoBackground")
                        .resizable()
                        .scaledToFit()
                        .frame(width: 64, height: 64)
                        .accessibilityHidden(true)
                    Text("XiaoZhi Bot")
                        .font(.system(size: HomeSpec.navTitleSize, weight: .semibold))
                    Text(NativeText("运行在手机上的 DeepSeek Harness", "DeepSeek Harness on your phone"))
                        .font(.system(size: 14))
                        .foregroundStyle(HomeSpec.textPlaceholder)
                }
                .frame(maxWidth: .infinity)
                .padding(.vertical, 12)
                .listRowBackground(Color.clear)
            }
            Section {
                LabeledContent(NativeText("版本", "Version"), value: Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "—")
                LabeledContent(NativeText("构建", "Build"), value: Bundle.main.infoDictionary?["CFBundleVersion"] as? String ?? "—")
            }
        }
        .homeGroupedList()
        .navigationTitle(NativeText("关于 XiaoZhi Bot", "About XiaoZhi Bot"))
        .navigationBarTitleDisplayMode(.inline)
        .trackDebugPage("native_settings_about_page")
    }
}
#if DEBUG
/// 预览用的一份消息,本地造的,不碰宿主。
enum PreviewChatItems {
    static let user1 = ChatItem(id: "p-u1", kind: .user, title: "你", text: "hello test 123")
    static let user2 = ChatItem(id: "p-u2", kind: .user, title: "你",
                                text: "Create note.txt in the workspace with content hello dsh")
    static let tool = ChatItem(id: "p-tool", kind: .toolCall, title: "工具",
                               text: "Read · Package.swift")
    static let assistantReply = ChatItem(id: "p-a1", kind: .assistant, title: "DSH", text: """
    先看了工程的入口,`.build` 目录已经在忽略列表里。

    ```swift
    let scheme = "PhoneDSHProbe"
    let destination = "platform=iOS Simulator"
    ```

    接下来我会把这一段改动落到 `ChatPage.swift`,然后重新编译验证。
    """)

    static var official: [ChatItem] {
        let now = Date()
        var rows: [ChatItem] = []
        var user = ChatItem(id: "official-user", kind: .user, title: "You",
                            text: "请把官方 DSH 的消息结构完整适配到 iOS 原生。")
        user.turn = 1
        user.timestamp = now.addingTimeInterval(-180)
        rows.append(user)
        var context = ChatItem(id: "official-context", kind: .context,
                               title: "DSH context · agent-instructions",
                               text: "PDSH_CONTEXT_INJECTION_MUST_NOT_APPEAR")
        context.turn = 1
        rows.append(context)
        var thinking = ChatItem(id: "official-thinking", kind: .reasoning, title: "思考",
                                text: "先对照官方事件结构。\n需要保留 thinking、工具和 Markdown 的原始顺序。\n\n再检查输入区和统计。")
        thinking.turn = 1
        rows.append(thinking)
        var bash = ChatItem(id: "official-bash", kind: .toolCall, title: "Tool call: bash", text: "")
        bash.turn = 1
        bash.callID = "official-bash-call"
        bash.toolName = "bash"
        bash.argumentsRaw = #"{"command":"xcodebuild test","description":"运行原生回归测试"}"#
        bash.arguments = .object(["command": .string("xcodebuild test"), "description": .string("运行原生回归测试")])
        bash.toolOutput = "12 tests passed"
        bash.toolMetadata = .object(["exitCode": .number(0)])
        bash.toolState = .ok
        rows.append(bash)
        let paths = ["DESIGN.md", "PRD.md", "app-map.md", "states.md", "NativeChat.swift", "NativeMarkdown.swift"]
        for (index, path) in paths.enumerated() {
            var edit = ChatItem(id: "official-edit-\(index)", kind: .toolCall, title: "Tool call: edit", text: "")
            edit.turn = 1
            edit.callID = "official-edit-call-\(index)"
            edit.toolName = "edit"
            edit.argumentsRaw = #"{"file_path":"docs/design/phone-dsh-app/\#(path)"}"#
            edit.arguments = .object([
                "file_path": .string("docs/design/phone-dsh-app/\(path)"),
                "old_string": .string("旧结构"),
                "new_string": .string("官方原生结构"),
            ])
            edit.toolOutput = "Updated"
            edit.toolState = .ok
            rows.append(edit)
        }
        var answer = ChatItem(id: "official-answer", kind: .assistant, title: "Assistant", text: """
        ## 官方消息结构

        正文支持 **粗体**、*斜体*、~~删除线~~、`Package.swift` 和 [安全链接](https://github.com/deepseek-ai/deepseek-harness)。

        - [x] thinking 与工具调用
        - [ ] iOS 原生 Markdown

        > 消息、过程和输入区使用同一套官方结构。

        | 模块 | 状态 |
        |:--|--:|
        | Markdown | 原生 |
        | TeX | $x^2 + y^2 = z^2$ |

        ```swift
        struct NativeChat: View {
            let official = true
        }
        ```

        $$
        E = mc^2
        $$

        原始 HTML 保持字面：<b>不会执行</b>。[^note]

        [^note]: 流式与历史恢复使用同一事件投影。
        """)
        answer.turn = 1
        answer.timestamp = now
        answer.messageID = "official-message"
        answer.turnUsage = NativeTurnUsage(value: .object([
            "inputTokens": .number(48_000), "outputTokens": .number(2_160),
            "cacheReadTokens": .number(150_000), "cacheWriteTokens": .number(0),
        ]))
        rows.append(answer)
        return rows
    }

    /// 一条很长的用户消息 + 一条长回答,用来验正文不折叠、行高不炸。
    static let longThread: [ChatItem] = [
        ChatItem(id: "p-l1", kind: .user, title: "你", text: draft5000),
        ChatItem(id: "p-l2", kind: .assistant, title: "DSH", text: String(repeating: "这段是模型的回答,用来核对长正文的行高与滚动是否正常。\n", count: 12))
    ]

    /// 5000 字,含换行、中英混排、长英文单词和数字,验输入框在极限下的样子。
    static let draft5000: String = {
        let unit = "把这句话放进输入框里,看看行高和滚动还正不正常。Mixed English words like accessibilityIdentifier and 1234567890 should wrap.\n"
        var text = ""
        while text.count < 5000 { text += unit }
        return String(text.prefix(5000))
    }()

    static let longCode = """
    let scheme = "PhoneDSHProbeExampleLongLineToCheckHorizontalScroll"
    let destination = "platform=iOS Simulator,id=65F16681"
    """

    static var assistant: [ChatItem] { [user1, tool, assistantReply] }
    static var failed: [ChatItem] { [user1, user2] }
    static var queued: [ChatItem] { [user1, ChatItem(id: "p-u3", kind: .user, title: "你",
                                                     text: "把这周的日志按天归档")] }
}
#endif

/// Marks a tab's root page: a push covers it (onDisappear) and a pop shows it
/// again (onAppear). Tabs switch by opacity, which fires neither, and sheets
/// leave the root on screen, so only navigation pushes hide the bar.
private struct TabRootTracker: ViewModifier {
    let tab: HomeTab
    let selectedTab: HomeTab
    @Binding var pushedTabs: Set<HomeTab>

    private var selected: Bool { selectedTab == tab }

    func body(content: Content) -> some View {
        content
            // The outer `tabPage` already applies `accessibilityHidden`, but a
            // `NavigationStack`/`List` is backed by UIKit. The inner modifier
            // and the UIKit gate below cover the collection-view rows that the
            // field AX tree still exposed for an unselected tab.
            .accessibilityHidden(!selected)
            .background(HomeTabAccessibilityGate(hidden: !selected, tab: tab))
            .onAppear { pushedTabs.remove(tab) }
            .onDisappear { pushedTabs.insert(tab) }
    }
}

/// Removes an unselected tab's UIKit-backed content from the accessibility
/// tree without removing it from the view hierarchy. All tab pages stay
/// mounted (drafts, scroll offsets and running turns survive a tab switch), so
/// conditional construction is not an option: a hidden `List` kept its rows in
/// the AX tree, and XCUITest's `isHittable` then reported the Bot card below it
/// as not hittable even though taps passed through.
///
/// Set `PDSH_TAB_AX_TRACE=1` to print which UIKit view was hidden; tests and
/// the field A/B can confirm the gate found the navigation/collection view.
private struct HomeTabAccessibilityGate: UIViewRepresentable {
    let hidden: Bool
    let tab: HomeTab

    func makeUIView(context: Context) -> GateView {
        GateView()
    }

    func updateUIView(_ uiView: GateView, context: Context) {
        uiView.configure(hidden: hidden, traceLabel: "tab=\(tab.rawValue)")
    }

    final class GateView: UIView {
        private var configured = false
        private var hiddenValue = false
        private var traceLabel = ""

        override init(frame: CGRect) {
            super.init(frame: frame)
            backgroundColor = .clear
            isUserInteractionEnabled = false
            isAccessibilityElement = false
        }

        @available(*, unavailable)
        required init?(coder: NSCoder) { fatalError("init(coder:) is not used") }

        override func didMoveToSuperview() {
            super.didMoveToSuperview()
            applyIfConfigured()
        }

        override func didMoveToWindow() {
            super.didMoveToWindow()
            applyIfConfigured()
        }

        func configure(hidden: Bool, traceLabel: String) {
            configured = true
            hiddenValue = hidden
            self.traceLabel = traceLabel
            applyIfConfigured()
        }

        private func applyIfConfigured() {
            guard configured, window != nil else { return }
            let target = findAccessibilityTarget()
            target?.accessibilityElementsHidden = hiddenValue
            target?.isAccessibilityElement = false
            if ProcessInfo.processInfo.environment["PDSH_TAB_AX_TRACE"] == "1" {
                let name = target.map { String(describing: type(of: $0)) } ?? "none"
                NSLog("[tab-ax] %@ hidden=%@ target=%@",
                      traceLabel, hiddenValue ? "true" : "false", name)
            }
        }

        /// A navigation controller is the whole tab page; otherwise fall back
        /// to the nearest list container. The window's root view is never
        /// hidden: if the only navigation controller found is the app root
        /// (some SwiftUI versions do not install one per NavigationStack), the
        /// collection view is the safe boundary.
        private func findAccessibilityTarget() -> UIView? {
            var current = superview
            var list: UIView?
            while let view = current {
                if let navigation = view as? UINavigationController,
                   let target = safeTarget(navigation.view) {
                    return target
                }
                if let navigation = view.next as? UINavigationController,
                   let target = safeTarget(navigation.view) {
                    return target
                }
                if list == nil, view is UICollectionView || view is UITableView {
                    list = view
                }

                current = view.superview
            }
            return list
        }

        private func safeTarget(_ target: UIView) -> UIView? {
            if target.superview is UIWindow { return nil }
            if let root = target.window?.rootViewController?.view, root === target { return nil }
            return target
        }
    }
}
