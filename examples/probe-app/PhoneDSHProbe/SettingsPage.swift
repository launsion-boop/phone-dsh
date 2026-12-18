// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — official settings information architecture.

import PhoneDSH
import PhoneDSHBLE
import PhoneDSHBot
import ProbeKit
import SwiftUI

enum NativeSettingsTab: String, CaseIterable, Identifiable {
    case general, models, plugins, permissions, presets

    var id: String { rawValue }
    var title: String {
        switch self {
        case .general: NativeText("通用设置", "General")
        case .models: NativeText("模型", "Models")
        case .plugins: NativeText("内置插件", "Built-in Plugins")
        case .permissions: NativeText("手机权限", "Phone Permissions")
        case .presets: NativeText("Agent 预设", "Agent Presets")
        }
    }
    var shortTitle: String {
        switch self {
        case .general: NativeText("通用", "General")
        case .models: NativeText("模型", "Models")
        case .plugins: NativeText("插件", "Plugins")
        case .permissions: NativeText("手机权限", "Permissions")
        case .presets: NativeText("预设", "Presets")
        }
    }
    var icon: String {
        switch self {
        case .general: "gearshape"
        case .models: "cylinder"
        case .plugins: "slider.horizontal.3"
        case .permissions: "hand.raised"
        case .presets: "person.2"
        }
    }
}

/// Where a `SettingsPage` sits: the full list in a sheet (with 完成), the
/// 我的 tab (profile plus the few entries people use), or the 设置 page the
/// tab pushes (everything the tab leaves out).
enum SettingsPageMode {
    case sheet, tab, more
}

enum PrimaryWorkspaceMode: Equatable {
    case bot, dsh
}

/// Typed Level-2 destinations pushed from the root "我的" (`SettingsPage`)
/// list. Using `NavigationLink(value:)` with a controlled `NavigationStack`
/// path lets `NativeShell` react at `t = 0ms` (same frame as the push) instead
/// of waiting for `onDisappear` after UIKit's 0.35s transition finishes.
enum SettingsSubpageRoute: Hashable {
    case engineRuntime
    case tonoAccount
    case modelProviders
    case visionModels
    case agentPresets
    case pluginsTools
    case devices
    case remoteConnections
    case moreSettings
    case walletTopup
    case walletUsage
    case folders
    case archivedSessions
    case phonePermissions
    case permissionDefaults
    case network
    case generalDisplay
    case about
    case meetingRecording
    #if DEBUG
    case developerFirmware
    #endif
}

/// Settings home: one grouped list in the phone's own settings shape. Every
/// row opens its page (or a menu for a one-of choice); nothing is edited
/// inline except those menus. Groups run from what you change most (models,
/// permissions) to what you read least (engine, about).
struct SettingsPage: View {
    var mode: SettingsPageMode
    var onOpenSession: () -> Void
    var activeWorkspaceMode: PrimaryWorkspaceMode
    var onSwitchWorkspaceMode: ((PrimaryWorkspaceMode) -> Void)?
    var showsDoneButton: Bool
    var leadingSafeInset: CGFloat
    var bottomSafeInset: CGFloat
    var isUnderLayer: Bool
    var topInset: CGFloat
    @Environment(\.dismiss) private var dismiss
    @Environment(\.homeInlineTopBar) private var inlineTopBar
    @State private var preferences = NativeChatPreferences.shared
    @State private var configuration = NativeConfigurationModel.shared
    @StateObject private var phonePermissions = PhonePermissionRequester.shared
    @State private var chat = ChatModel.shared
    @State private var management = DSHManagementModel.shared
    @Environment(\.workspaceModels) private var workspaceModels
    /// Deep entry (`SettingsPage(initialTab:)`) pushes that page on appear.
    @State private var deepLink: NativeSettingsTab?
    /// A wallet page opened from the account card (充值 / 用量 / 明细).
    @State private var walletRoute: SettingsSubpageRoute?
    @Environment(\.settingsRouteOpener) private var routeOpener

    @State private var showSchedules = false
    /// Settings-level replay of the first-run onboarding, so a person who skipped or
    /// rushed it can walk through it again without reinstalling (the flow is the same
    /// `OnboardingTestFlowView` the host shows on launch).
    @State private var showReplayOnboarding = false
    @State private var account: TonoAccountState = .signedOut(notice: nil)
    @State private var meetingStore = MeetingRecordingStore.shared

    init(initialTab: NativeSettingsTab = .general, isTab: Bool = false,
         onOpenSession: @escaping () -> Void = {},
         activeWorkspaceMode: PrimaryWorkspaceMode = .bot,
         onSwitchWorkspaceMode: ((PrimaryWorkspaceMode) -> Void)? = nil,
         showsDoneButton: Bool = false,
         leadingSafeInset: CGFloat = 0,
         bottomSafeInset: CGFloat = 0,
         isUnderLayer: Bool = false,
         topInset: CGFloat = 0) {
        self.init(mode: isTab ? .tab : .sheet, initialTab: initialTab,
                  onOpenSession: onOpenSession,
                  activeWorkspaceMode: activeWorkspaceMode,
                  onSwitchWorkspaceMode: onSwitchWorkspaceMode,
                  showsDoneButton: showsDoneButton,
                  leadingSafeInset: leadingSafeInset,
                  bottomSafeInset: bottomSafeInset,
                  isUnderLayer: isUnderLayer,
                  topInset: topInset)
    }

    init(mode: SettingsPageMode, initialTab: NativeSettingsTab = .general,
         onOpenSession: @escaping () -> Void = {},
         activeWorkspaceMode: PrimaryWorkspaceMode = .bot,
         onSwitchWorkspaceMode: ((PrimaryWorkspaceMode) -> Void)? = nil,
         showsDoneButton: Bool = false,
         leadingSafeInset: CGFloat = 0,
         bottomSafeInset: CGFloat = 0,
         isUnderLayer: Bool = false,
         topInset: CGFloat = 0) {
        self.mode = mode
        self.onOpenSession = onOpenSession
        self.activeWorkspaceMode = activeWorkspaceMode
        self.onSwitchWorkspaceMode = onSwitchWorkspaceMode
        self.showsDoneButton = showsDoneButton
        self.leadingSafeInset = leadingSafeInset
        self.bottomSafeInset = bottomSafeInset
        self.isUnderLayer = isUnderLayer
        self.topInset = topInset
        _deepLink = State(initialValue: initialTab == .general ? nil : initialTab)
    }

    var body: some View {
        VStack(spacing: 0) {
            if isUnderLayer {
                HStack {
                    Text(title)
                        .font(.system(size: 21, weight: .bold))
                        .foregroundStyle(HomeSpec.textPrimary)
                    Spacer(minLength: 8)
                }
                .padding(.leading, 20)
                .padding(.trailing, inlineTopBar?.trailingOcclusionWidth ?? 20)
                .padding(.top, inlineTopBar?.topPadding ?? (topInset > 0 ? topInset + 8 : 12))
                .padding(.bottom, 6)
                .frame(minHeight: 44)
                .background(HomeSpec.recessedPage)
            }
            if isUnderLayer {
                List {
                    planASections
                }
                .homeGroupedList(recessed: true)
                .listSectionSpacing(16)
                .environment(\.defaultMinListHeaderHeight, 0)
                .contentMargins(.bottom, bottomSafeInset, for: .scrollContent)
            } else {
                List {
                    planASections
                }
                .homeGroupedList(recessed: false)
                .contentMargins(.bottom, bottomSafeInset, for: .scrollContent)
            }
        }
        .ignoresSafeArea(.container, edges: (isUnderLayer && inlineTopBar != nil) ? .top : [])
        .padding(.leading, leadingSafeInset)
        .background((isUnderLayer ? HomeSpec.recessedPage : HomeSpec.page).ignoresSafeArea())
        .tint(HomeSpec.textPrimary)
        .navigationTitle(title)
        .navigationBarTitleDisplayMode(.inline)
        .toolbar(isUnderLayer ? .hidden : .visible, for: .navigationBar)
        .toolbar {
            if mode == .sheet || showsDoneButton {
                ToolbarItem(placement: .confirmationAction) {
                    Button { dismiss() } label: {
                        Image(systemName: "checkmark")
                    }
                    .accessibilityLabel(NativeText("完成", "Done"))
                    .accessibilityIdentifier("settings.done")
                }
            }
        }
        .sheet(isPresented: $showSchedules) {
            NavigationStack { NativeAutomationPage() }
                .homeSheetChrome()
        }
        .fullScreenCover(isPresented: $showReplayOnboarding) {
            OnboardingTestFlowView(restoringFromResume: false, isFirstRun: false)
        }
        .navigationDestination(for: SettingsSubpageRoute.self) { route in
            subpageDestination(route)
                .toolbar(.visible, for: .navigationBar)
        }
        .navigationDestination(item: $deepLink) { tab in deepPage(tab) }
        .navigationDestination(item: $walletRoute) { route in
            subpageDestination(route)
                .toolbar(.visible, for: .navigationBar)
        }
        .task {
            await configuration.refresh()
            await phonePermissions.refresh()
            await management.refresh()
        }
        .task {
            for await value in await TonoAccountSession.shared.states() { account = value }
        }
        .trackDebugPage("settings_page")
    }

    private var title: String {
        switch mode {
        case .tab: NativeText("我的", "Me")
        case .sheet, .more: NativeText("设置", "Settings")
        }
    }

    // MARK: - Plan A Refined IA (All 26 Settings Items, Zero Duplication)

    /// Unified Plan A sections: Account, Models & Agents, Devices & Connections,
    /// Automation & Data, Permissions & Security, General & About, and DEBUG
    /// developer firmware tools. Keeps original transparent SF Symbols icons.
    @ViewBuilder private var planASections: some View {
        let cardColor: Color? = nil

        if chat.engineNeedsReset {
            Section {
                restartEngineButton
            } footer: {
                restartEngineFooter
            }
            .listRowBackground(cardColor)
        }

        Section {
            MeAccountCard(account: account) { destination in
                let route: SettingsSubpageRoute = switch destination {
                case .account: .tonoAccount
                case .topup: .walletTopup
                case .usage: .walletUsage
                }
                // Through the shell's path when there is one, so the session
                // panel closes as it does for every other row.
                if let routeOpener { routeOpener.open(route) } else { walletRoute = route }
            }
            .listRowInsets(EdgeInsets())
            .listRowBackground(Color.clear)
        }

        // 我的: what is used every day. Everything else lives in 更多设置 (MoreSettingsHubPage).
        Section {
            routeLink(NativeText("模型服务", "Model providers"), icon: "cpu", route: .modelProviders)
                .accessibilityIdentifier("settings.row.modelProvider")
            if ProductSurface.showsDSHWorkspace {
                Button { showSchedules = true } label: {
                    SettingsRowLabel(title: NativeText("定时任务", "Scheduled tasks"), icon: "clock",
                                     value: management.scheduleRecords.isEmpty ? nil : "\(management.scheduleRecords.count)")
                }
                .accessibilityIdentifier("settings.row.schedules")
            }
            routeLink(NativeText("手机权限", "Phone permissions"), icon: "hand.raised",
                      route: .phonePermissions)
                .accessibilityIdentifier("settings.row.phonePermissions")
            routeLink(NativeText("设备", "Devices"), icon: "dot.radiowaves.left.and.right", route: .devices)
                .accessibilityIdentifier("settings.devices")
            Button { AppBrowserController.shared.openBrowserUI() } label: {
                HStack(spacing: 6) {
                    SettingsRowLabel(title: NativeText("Agent 浏览器", "Agent Browser"), icon: "safari",
                                     value: builtInBrowserSummary)
                    Image(systemName: "chevron.right")
                        .font(.system(size: 13, weight: .semibold))
                        .foregroundStyle(HomeSpec.textPlaceholder.opacity(0.75))
                }
            }
            .accessibilityIdentifier("settings.row.builtInBrowser")
            routeLink(NativeText("会议录音与纪要", "Meeting recording"), icon: "waveform.and.mic",
                      value: meetingRecordingValue, route: .meetingRecording)
                .accessibilityIdentifier("settings.row.meetingRecording")
            if ProductSurface.showsDSHWorkspace {
                NavigationLink { WorkspaceFoldersPage() } label: {
                    SettingsRowLabel(title: NativeText("文件夹", "Folders"), icon: "folder",
                                     value: management.workspaces.isEmpty ? nil : "\(management.workspaces.count)")
                }
                .accessibilityIdentifier("settings.row.folders")
            }
            routeLink(NativeText("更多设置", "More settings"), icon: "ellipsis.circle", route: .moreSettings)
                .accessibilityIdentifier("settings.row.moreSettings")
        }
        .listRowBackground(cardColor)
    }

    private var phonePermissionsLink: some View {
        routeLink(NativeText("手机权限", "Phone permissions"), icon: "hand.raised",
                  route: .phonePermissions)
    }

    private var archivedLink: some View {
        routeLink(NativeText("已归档会话", "Archived sessions"), icon: "archivebox",
                  value: management.archivedSessions.isEmpty ? nil : "\(management.archivedSessions.count)",
                  route: .archivedSessions)
    }

    /// The account comes first on 我的: signed out its value reads 未登录 · 点此登录, signed in the
    /// phone tail; the page it opens signs in and out (spec/v1/tono-account.md §3).
    private var accountLink: some View {
        routeLink(NativeText("Tono 账号", "Tono account"), icon: "person.crop.circle",
                  value: accountValue, route: .tonoAccount)
    }

    private var accountValue: String {
        guard case .signedIn(let summary) = account else { return NativeText("未登录 · 点此登录", "Signed out · Sign in") }
        return summary.phoneHint.map { NativeText("尾号 \($0)", "…\($0)") } ?? NativeText("已登录", "Signed in")
    }

    private var bluetoothDeviceSummary: String {
        let connected = BLEDeviceStore.shared.devices.filter { $0.state == "已连接" }
        if connected.count == 1, let first = connected.first {
            return first.name
        }
        if connected.count > 1 {
            return String(format: NativeText("已连 %d 台", "%d connected"), connected.count)
        }
        return NativeText("蓝牙", "Bluetooth")
    }

    private var appVersionText: String {
        Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "—"
    }

    private var restartEngineButton: some View {
        Button {
            Task { await chat.restartEngine() }
        } label: {
            SettingsRowLabel(title: NativeText("重新启动引擎", "Restart engine"), icon: "arrow.clockwise")
        }
    }

    private var restartEngineFooter: some View {
        Text(NativeText(
            "上次启动失败后引擎不会自动重试。重新启动会确认这次失败并重新启动，会话数据不受影响。",
            "The engine does not retry after a failure. Restarting acknowledges it and boots again; session data is kept."))
    }

    private var builtInBrowserSummary: String? {
        let browser = AppBrowserController.shared
        guard let active = browser.activeTab, active.url != "about:blank", !active.url.isEmpty else {
            return nil
        }
        return URL(string: active.url)?.host ?? (browser.tabs.count > 1 ? "\(browser.tabs.count)" : nil)
    }

    private var meetingRecordingValue: String? {
        if meetingStore.isLiveSessionActive { return NativeText("录音中", "Recording") }
        return meetingStore.meetings.isEmpty ? nil : "\(meetingStore.meetings.count)"
    }

    private var engineLabel: String {
        if !chat.isStarted { return chat.busy ? NativeText("引擎启动中", "Engine starting") : NativeText("引擎未启动", "Engine stopped") }
        if providerNeedsKey { return NativeText("待配置模型服务", "Model provider needed") }
        return chat.turnRunning ? NativeText("运行中", "Running") : NativeText("引擎就绪", "Engine ready")
    }

    private var providerNeedsKey: Bool {
        ModelProviderReadiness.needsSetup(signedIn: account.isSignedIn)
    }

    private func routeLink(_ title: String, icon: String, value: String? = nil,
                           route: SettingsSubpageRoute) -> some View {
        NavigationLink(value: route) {
            SettingsRowLabel(title: title, icon: icon, value: value)
        }
    }

    @ViewBuilder
    private func subpageDestination(_ route: SettingsSubpageRoute) -> some View {
        switch route {
        case .engineRuntime: EngineRuntimeSettingsPage(chat: chat)
        case .tonoAccount: TonoAccountPage()
        case .walletTopup: TonoAccountPage(focus: TonoAccountPage.topupSection)
        case .walletUsage: TonoAccountPage(focus: TonoAccountPage.usageSection)
        case .modelProviders: ModelProviderSettingsPage()
        case .visionModels: ModelProviderSettingsPage(initialKind: .ui)
        case .agentPresets: NativeAgentPresetsPage(onOpenSession: openedPresetSession)
        case .pluginsTools: NativeConfigurationPage()
        case .devices: DevicesHubPage()
        case .remoteConnections: RemoteConnectionsSettingsPage()
        case .moreSettings:
            MoreSettingsHubPage(
                chat: chat,
                management: management,
                permissionTitle: permissionTitle,
                engineLabel: engineLabel,
                builtInBrowserSummary: builtInBrowserSummary,
                meetingRecordingValue: meetingRecordingValue,
                appVersionText: appVersionText,
                onReplayOnboarding: { showReplayOnboarding = true }
            )
        case .folders: WorkspaceFoldersPage()
        case .archivedSessions: ArchivedSessionsPage()
        case .phonePermissions: PhonePermissionsPage(embedded: true)
        case .permissionDefaults: PermissionDefaultsPage()
        case .network: EgressAllowListPage()
        case .generalDisplay: GeneralDisplaySettingsPage()
        case .about: AboutHubSettingsPage(onReplayOnboarding: { showReplayOnboarding = true })
        case .meetingRecording: MeetingRecordingHubView()
        #if DEBUG
        case .developerFirmware: DeveloperFirmwareSettingsPage()
        #endif
        }
    }

    @ViewBuilder private func deepPage(_ tab: NativeSettingsTab) -> some View {
        switch tab {
        case .general: EmptyView()
        case .models: ModelProviderSettingsPage()
        case .plugins: NativeConfigurationPage()
        case .permissions: PhonePermissionsPage(embedded: true)
        case .presets: NativeAgentPresetsPage(onOpenSession: openedPresetSession)
        }
    }

    private func openedPresetSession() {
        dismiss()
        onOpenSession()
    }

    private var permissionTitle: String {
        guard let id = configuration.defaultPermissionMode else { return NativeText("未设置", "Not set") }
        return nativePermissionModeTitle(id: id)
    }
}

/// One settings row: 24pt glyph, 16pt title, optional 15pt value on the right
/// (HomeSpec ink: primary title, placeholder value).
struct SettingsRowLabel: View {
    let title: String
    let icon: String
    var value: String?

    var body: some View {
        HStack(spacing: 12) {
            Image(systemName: icon)
                .font(.system(size: 17, weight: .regular))
                .foregroundStyle(HomeSpec.textPrimary)
                .frame(width: 24, height: 24)
            Text(title)
                .font(.system(size: HomeSpec.bodySize))
                .foregroundStyle(HomeSpec.textPrimary)
                .lineLimit(1)
            Spacer(minLength: 8)
            if let value {
                Text(value)
                    .font(.system(size: 15))
                    .foregroundStyle(HomeSpec.textPlaceholder)
                    .lineLimit(1)
            }
        }
        .frame(minHeight: 32)
    }
}

// MARK: - Plan A Secondary Aggregation Pages

/// 更多设置: Folders, default permission, network access, devices/remote bridges,
/// engine and runtime, onboarding replay, plus DEBUG developer tools.
private struct MoreSettingsHubPage: View {
    var chat: ChatModel
    var management: DSHManagementModel
    var permissionTitle: String
    var engineLabel: String
    var builtInBrowserSummary: String?
    var meetingRecordingValue: String?
    var appVersionText: String
    var onReplayOnboarding: () -> Void

    var body: some View {
        List {
            Section {
                NavigationLink(value: SettingsSubpageRoute.generalDisplay) {
                    SettingsRowLabel(title: NativeText("通用与显示", "General and display"), icon: "gearshape")
                }
                .accessibilityIdentifier("settings.row.generalDisplay")
            }

            QuietSettingsSection()

            if ProductSurface.showsDSHWorkspace {
                Section(NativeText("智能体与工具", "Agents and tools")) {
                    NavigationLink(value: SettingsSubpageRoute.agentPresets) {
                        SettingsRowLabel(title: NativeText("Agent 预设", "Agent presets"), icon: "person.2")
                    }
                    .accessibilityIdentifier("settings.row.agentPresets")
                    NavigationLink(value: SettingsSubpageRoute.pluginsTools) {
                        SettingsRowLabel(title: NativeText("插件与工具", "Plugins and tools"), icon: "puzzlepiece.extension")
                    }
                    .accessibilityIdentifier("settings.row.pluginsTools")
                    NavigationLink(value: SettingsSubpageRoute.archivedSessions) {
                        SettingsRowLabel(title: NativeText("已归档会话", "Archived sessions"), icon: "archivebox",
                                         value: management.archivedSessions.isEmpty ? nil : "\(management.archivedSessions.count)")
                    }
                    .accessibilityIdentifier("settings.row.archivedSessions")
                }
            }

            Section(NativeText("数据与权限", "Data and permissions")) {
                if ProductSurface.showsDSHWorkspace {
                    NavigationLink { PermissionDefaultsPage() } label: {
                        SettingsRowLabel(title: NativeText("新会话默认权限", "Default permission"), icon: "lock.shield",
                                         value: permissionTitle)
                    }
                    .accessibilityIdentifier("settings.row.permissionDefaults")
                }
                NavigationLink { EgressAllowListPage() } label: {
                    SettingsRowLabel(title: NativeText("网络访问", "Network access"), icon: "network")
                }
                .accessibilityIdentifier("settings.row.network")
            }

            Section(NativeText("开发与引擎", "Development and engine")) {
                NavigationLink { RemoteConnectionsSettingsPage() } label: {
                    SettingsRowLabel(title: NativeText("远程与扩展连接", "Remote and extensions"), icon: "link")
                }
                .accessibilityIdentifier("settings.row.remoteConnections")
                NavigationLink { EngineRuntimeSettingsPage(chat: chat) } label: {
                    SettingsRowLabel(title: NativeText("引擎与运行状态", "Engine and runtime"),
                                     icon: "bolt.horizontal", value: engineLabel)
                }
                .accessibilityIdentifier("settings.row.engineRuntime")
                Button { onReplayOnboarding() } label: {
                    SettingsRowLabel(title: NativeText("重新体验新手引导", "Replay onboarding"), icon: "sparkles")
                }
                .accessibilityIdentifier("settings.row.replayOnboarding")
                NavigationLink(value: SettingsSubpageRoute.about) {
                    SettingsRowLabel(title: NativeText("关于 XiaoZhi Bot", "About XiaoZhi Bot"), icon: "info.circle",
                                     value: appVersionText)
                }
                .accessibilityIdentifier("settings.row.about")
            }

            #if DEBUG
            Section(NativeText("开发者（仅 DEBUG）", "Developer (DEBUG)")) {
                NavigationLink { DeveloperFirmwareSettingsPage() } label: {
                    SettingsRowLabel(title: NativeText("板子与固件工具", "Board and firmware tools"), icon: "hammer")
                }
                .accessibilityIdentifier("settings.row.developerFirmware")
            }
            #endif
        }
        .homeGroupedList()
        .navigationTitle(NativeText("更多设置", "More settings"))
        .navigationBarTitleDisplayMode(.inline)
        .toolbar(.visible, for: .navigationBar)
    }
}

/// 远程与扩展连接: MCP & LAN, SSH hosts, GitHub Agent, and Android ADB.
private struct RemoteConnectionsSettingsPage: View {
    var body: some View {
        List {
            Section(NativeText("协议与主机", "Protocols and hosts")) {
                NavigationLink { MCPSettingsPage() } label: {
                    SettingsRowLabel(title: NativeText("MCP 与局域网设备", "MCP and LAN devices"),
                                     icon: "server.rack")
                }
                if ProductSurface.showsDSHWorkspace {
                    NavigationLink { SSHSettingsPage() } label: {
                        SettingsRowLabel(title: NativeText("SSH 主机", "SSH hosts"),
                                         icon: "terminal",
                                         value: "\(SSHSettingsStore.shared.connections.count)")
                    }
                }
            }
            if ProductSurface.showsDSHWorkspace {
                Section(NativeText("开发与跨端桥接", "Development and cross-device bridges")) {
                    NavigationLink { GitHubAgentSettingsPage() } label: {
                        SettingsRowLabel(title: NativeText("GitHub Agent", "GitHub agent"),
                                         icon: "chevron.left.forwardslash.chevron.right")
                    }
                    NavigationLink { AndroidADBSettingsPage() } label: {
                        SettingsRowLabel(title: NativeText("Android ADB", "Android ADB"),
                                         icon: "iphone.gen3")
                    }
                }
            }
        }
        .homeGroupedList()
        .navigationTitle(NativeText("远程与扩展连接", "Remote and extensions"))
        .navigationBarTitleDisplayMode(.inline)
        .toolbar(.visible, for: .navigationBar)
        .trackDebugPage("settings_remote_connections_page")
    }
}

/// 通用与显示: appearance, language, text size, conversation work details, and shortcuts.
private struct GeneralDisplaySettingsPage: View {
    @State private var preferences = NativeChatPreferences.shared

    var body: some View {
        List {
            Section(NativeText("界面与语言", "Interface and language")) {
                Picker(selection: Binding(get: { preferences.appearance },
                                          set: { preferences.setAppearance($0) })) {
                    Text(NativeText("跟随系统", "System")).tag(NativeAppearance.system)
                    Text(NativeText("浅色", "Light")).tag(NativeAppearance.light)
                    Text(NativeText("深色", "Dark")).tag(NativeAppearance.dark)
                } label: {
                    SettingsRowLabel(title: NativeText("外观", "Appearance"), icon: "circle.lefthalf.filled")
                }
                Picker(selection: Binding(get: { preferences.language },
                                          set: { preferences.setLanguage($0) })) {
                    Text(NativeText("跟随系统", "System")).tag(NativeLocalePreference.system)
                    Text("中文").tag(NativeLocalePreference.zh)
                    Text("English").tag(NativeLocalePreference.en)
                } label: {
                    SettingsRowLabel(title: NativeText("语言", "Language"), icon: "globe")
                }
                NavigationLink { FontSizeSettingsPage() } label: {
                    SettingsRowLabel(title: NativeText("字号", "Text size"),
                                     icon: "textformat.size",
                                     value: "\(preferences.fontSize(for: .text))")
                }
            }
            Section(NativeText("对话体验", "Conversation experience")) {
                NavigationLink { ConversationSettingsPage() } label: {
                    SettingsRowLabel(title: NativeText("工作过程", "Work details"),
                                     icon: "list.bullet.rectangle")
                }
                NavigationLink { NativeShortcutsPage() } label: {
                    SettingsRowLabel(title: NativeText("快捷键", "Shortcuts"),
                                     icon: "command")
                }
            }
        }
        .homeGroupedList()
        .navigationTitle(NativeText("通用与显示", "General and display"))
        .navigationBarTitleDisplayMode(.inline)
        .toolbar(.visible, for: .navigationBar)
        .trackDebugPage("settings_general_display_page")
    }
}

/// 引擎与运行状态: live engine status, runtime details, and restart when needed.
private struct EngineRuntimeSettingsPage: View {
    var chat: ChatModel

    var body: some View {
        List {
            Section {
                SettingsRowLabel(title: NativeText("引擎状态", "Engine"),
                                 icon: "bolt.horizontal",
                                 value: chat.hostState)
                NavigationLink { RuntimeDetailsPage(model: chat) } label: {
                    SettingsRowLabel(title: NativeText("运行状态", "Runtime details"),
                                     icon: "waveform.path.ecg")
                }
                if chat.engineNeedsReset {
                    Button {
                        Task { await chat.restartEngine() }
                    } label: {
                        SettingsRowLabel(title: NativeText("重新启动引擎", "Restart engine"),
                                         icon: "arrow.clockwise")
                    }
                }
            } header: {
                Text(NativeText("核心引擎", "Core engine"))
            } footer: {
                if chat.engineNeedsReset {
                    Text(NativeText(
                        "上次启动失败后引擎不会自动重试。重新启动会确认这次失败并重新启动，会话数据不受影响。",
                        "The engine does not retry after a failure. Restarting acknowledges it and boots again; session data is kept."))
                }
            }
        }
        .homeGroupedList()
        .navigationTitle(NativeText("引擎与运行状态", "Engine and runtime"))
        .navigationBarTitleDisplayMode(.inline)
        .toolbar(.visible, for: .navigationBar)
        .trackDebugPage("settings_engine_runtime_page")
    }
}

/// 关于 XiaoZhi Bot: About details, version number, and open-source licenses.
private struct AboutHubSettingsPage: View {
    /// Replays the first-run onboarding from 通用与关于 › 关于 XiaoZhi Bot.
    var onReplayOnboarding: (() -> Void)?

    private var versionString: String {
        Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "—"
    }

    var body: some View {
        List {
            Section(NativeText("应用信息", "App information")) {
                NavigationLink { SettingsAboutPage() } label: {
                    SettingsRowLabel(title: NativeText("关于 XiaoZhi Bot", "About XiaoZhi Bot"),
                                     icon: "info.circle")
                }
                SettingsRowLabel(title: NativeText("版本", "Version"),
                                 icon: "number",
                                 value: versionString)
                NavigationLink { LicensesPage() } label: {
                    SettingsRowLabel(title: NativeText("开源许可", "Open-source licenses"),
                                     icon: "doc.text")
                }
                if let onReplayOnboarding {
                    Button { onReplayOnboarding() } label: {
                        SettingsRowLabel(title: NativeText("重新体验新手引导", "Replay onboarding"),
                                         icon: "sparkles")
                    }
                    .accessibilityIdentifier("settings.row.replayOnboarding.about")
                }
            }
        }
        .homeGroupedList()
        .navigationTitle(NativeText("关于 XiaoZhi Bot", "About XiaoZhi Bot"))
        .navigationBarTitleDisplayMode(.inline)
        .toolbar(.visible, for: .navigationBar)
        .trackDebugPage("settings_about_page")
    }
}

#if DEBUG
/// 板子与固件工具（仅 DEBUG）: USB OTA, firmware builder, and Xiaozhi firmware.
private struct DeveloperFirmwareSettingsPage: View {
    var body: some View {
        List {
            Section(NativeText("硬件板子工具", "Hardware board tools")) {
                NavigationLink { TonoLinkUSBOTAPage() } label: {
                    SettingsRowLabel(title: NativeText("板子固件（USB）", "Board firmware (USB)"),
                                     icon: "cable.connector")
                }
                NavigationLink { FirmwareBuilderPage() } label: {
                    SettingsRowLabel(title: NativeText("固件构建", "Firmware builder"),
                                     icon: "hammer")
                }
                NavigationLink { XiaozhiFirmwarePage() } label: {
                    SettingsRowLabel(title: NativeText("小智固件（仅 DEBUG）", "Xiaozhi firmware (DEBUG)"),
                                     icon: "antenna.radiowaves.left.and.right")
                }
            }
        }
        .homeGroupedList()
        .navigationTitle(NativeText("板子与固件工具", "Board and firmware tools"))
        .navigationBarTitleDisplayMode(.inline)
        .toolbar(.visible, for: .navigationBar)
        .trackDebugPage("settings_developer_firmware_page")
    }
}
#endif

/// 字号: the three text roles, each a stepper plus an optional font family.
private struct FontSizeSettingsPage: View {
    @State private var preferences = NativeChatPreferences.shared

    var body: some View {
        List {
            section(.text, NativeText("会话内容", "Conversation"))
            section(.code, NativeText("代码", "Code"))
            section(.terminal, NativeText("终端", "Terminal"))
        }
        .homeGroupedList()
        .navigationTitle(NativeText("字号", "Text size"))
        .navigationBarTitleDisplayMode(.inline)
        .trackDebugPage("settings_font_size_page")
    }

    private func section(_ role: NativeFontRole, _ title: String) -> some View {
        let size = preferences.fontSize(for: role)
        return Section {
            Stepper(value: Binding(get: { size }, set: { preferences.setFontSize(role, $0) }),
                    in: role.sizeRange) {
                LabeledContent(NativeText("字号", "Size"), value: "\(size) pt")
            }
            TextField(NativeText("字体（留空使用系统默认）", "Font family (system default)"), text: Binding(
                get: { preferences.fontFamily(for: role) },
                set: { preferences.setFontFamily(role, $0) }))
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
        } header: {
            Text(title)
        } footer: {
            if let missing = preferences.fontFamilyError(for: role) {
                Text(String(format: NativeText("未安装字体 %@，将使用系统回退字体", "Font %@ is unavailable; system fallback will be used"), missing))
            }
        }
    }
}

/// 工作过程: how the transcript shows and folds the agent's work, and what
/// sending does while it is busy.
private struct ConversationSettingsPage: View {
    @State private var preferences = NativeChatPreferences.shared

    var body: some View {
        List {
            Section {
                Picker(NativeText("显示方式", "Show"), selection: Binding(
                    get: { preferences.transcriptView }, set: { preferences.setTranscriptView($0) })) {
                    Text(NativeText("简洁", "Compact")).tag(NativeTranscriptViewMode.compact)
                    Text(NativeText("标准", "Standard")).tag(NativeTranscriptViewMode.standard)
                    Text(NativeText("详细", "Detailed")).tag(NativeTranscriptViewMode.detailed)
                    Text(NativeText("完全展开", "Verbose")).tag(NativeTranscriptViewMode.verbose)
                }
                Picker(NativeText("收起时机", "Collapse"), selection: Binding(
                    get: { preferences.collapseTiming }, set: { preferences.setCollapseTiming($0) })) {
                    Text(NativeText("回答结束后", "After completion")).tag(NativeCollapseTiming.completion)
                    Text(NativeText("下次有新消息时", "With the next input")).tag(NativeCollapseTiming.nextInput)
                }
                Toggle(NativeText("显示代码工作视图", "Show code work"), isOn: Binding(
                    get: { preferences.developerTools }, set: { preferences.setDeveloperTools($0) }))
            } header: {
                Text(NativeText("工作步骤", "Work steps"))
            }

            Section {
                Picker(NativeText("任务进行中发送", "While busy"), selection: Binding(
                    get: { preferences.busyEnterMode }, set: { preferences.setBusyEnterMode($0) })) {
                    Text(NativeText("排队发送", "Queue")).tag("queue")
                    Text(NativeText("引导当前任务", "Steer")).tag("steer")
                }
                Picker(NativeText("性能与用量", "Performance and usage"), selection: Binding(
                    get: { preferences.performanceUsage }, set: { preferences.setPerformanceUsage($0) })) {
                    Text(NativeText("简洁", "Compact")).tag(NativePerformanceUsage.compact)
                    Text(NativeText("详细", "Detailed")).tag(NativePerformanceUsage.detailed)
                }
            } header: {
                Text(NativeText("发送与用量", "Sending and usage"))
            }
        }
        .homeGroupedList()
        .navigationTitle(NativeText("工作过程", "Work details"))
        .navigationBarTitleDisplayMode(.inline)
        .trackDebugPage("settings_conversation_page")
    }
}

/// 已归档会话: everything archived from the drawer, each restorable.
private struct ArchivedSessionsPage: View {
    @State private var management = DSHManagementModel.shared

    var body: some View {
        List {
            if management.archivedSessions.isEmpty {
                Section {
                    Text(NativeText("没有已归档的会话", "No archived sessions"))
                        .font(.system(size: HomeSpec.bodySize))
                        .foregroundStyle(HomeSpec.textSecondary)
                        .padding(.vertical, 6)
                }
            } else {
                Section {
                    ForEach(management.archivedSessions) { session in
                        HStack(spacing: 12) {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(DrawerTitles.sessionTitle(session.title, index: 1))
                                    .font(.system(size: HomeSpec.bodySize))
                                    .foregroundStyle(HomeSpec.textPrimary)
                                    .lineLimit(1)
                                Text(SessionTime.relative(session.updatedAt))
                                    .font(.system(size: 13))
                                    .foregroundStyle(HomeSpec.textPlaceholder)
                            }
                            Spacer(minLength: 8)
                            Button(NativeText("恢复", "Restore")) {
                                Task { await management.unarchive(session) }
                            }
                            .font(.system(size: 15, weight: .medium))
                            .foregroundStyle(HomeSpec.textPrimary)
                            .buttonStyle(.borderless)
                        }
                        .frame(minHeight: 44)
                    }
                }
            }
        }
        .homeGroupedList()
        .navigationTitle(NativeText("已归档会话", "Archived sessions"))
        .navigationBarTitleDisplayMode(.inline)
        .task { await management.refresh() }
        .trackDebugPage("settings_archived_sessions_page")
    }
}

func nativePermissionModeTitle(id: String, fallback: String? = nil) -> String {
    switch id {
    case "read-only", "phone-read-only": NativeText("仅可查看", "Read only")
    case "workspace-write", "phone": NativeText("工作区内修改", "Workspace write")
    case "danger-full-access", "bypassPermissions": NativeText("完全权限", "Full access")
    default: fallback ?? AccessModeWording.title(for: id) ?? id
    }
}

private struct PermissionDefaultsPage: View {
    @State private var model = NativeConfigurationModel.shared

    var body: some View {
        List {
            Section {
                if !model.canEditDefaultPermission {
                    Text(nativeConfigurationError(model.defaultPermissionReadOnlyReason))
                        .font(.callout).foregroundStyle(.secondary)
                }
                ForEach(model.defaultPermissionModes) { mode in
                    Button {
                        Task { _ = await model.setDefaultPermissionMode(mode.id) }
                    } label: {
                        HStack {
                            Text(nativePermissionModeTitle(id: mode.id, fallback: mode.name))
                            Spacer()
                            if model.defaultPermissionMode == mode.id {
                                Image(systemName: "checkmark").foregroundStyle(Color.accentColor)
                            }
                        }
                    }
                    .disabled(!model.canEditDefaultPermission)
                }
            } header: {
                Text(NativeText("默认权限", "Default permission"))
            } footer: {
                Text(NativeText("只影响之后新开的会话，当前会话保持不变。", "Only new sessions use this default; the current session is unchanged."))
            }
            if let error = model.permissionCatalogError ?? model.settingsError {
                Section { Text(error).foregroundStyle(.red) }
            }
            if let error = model.error {
                Section { Text(nativeConfigurationError(error)).foregroundStyle(.red) }
            }
        }
        .homeGroupedList()
        .navigationTitle(NativeText("新会话默认权限", "Default permission"))
        .task { await model.refresh() }
        .trackDebugPage("settings_permission_defaults_page")
    }
}

private struct LicensesPage: View {
    var body: some View {
        List {
            LabeledContent("SwiftTerm", value: "MIT")
            LabeledContent("Citadel / BigInt", value: "MIT")
            LabeledContent("swift-nio", value: "Apache 2.0")
            NavigationLink("SSH 组件许可全文") {
                ScrollView {
                    Text((Bundle.main.url(forResource: "SSH-LICENSES", withExtension: "txt")
                        .flatMap { try? String(contentsOf: $0, encoding: .utf8) }) ?? "许可文件不可用")
                        .font(.caption.monospaced()).padding().textSelection(.enabled)
                }.navigationTitle("SSH 组件许可")
            }
        }
        .homeGroupedList()
        .navigationTitle(NativeText("开源许可", "Open-source licenses"))
        .trackDebugPage("settings_licenses_page")
    }
}


// MARK: - 勿扰 (shared by every Bot)

/// 勿扰 and 夜间安静: one host setting for all Bots (spec bot-info §打扰设置).
/// Saved at once; every running Bot's scheduler is told right away.
private struct QuietSettingsSection: View {
    @State private var settings = ProactiveSettingsStore.shared.settings()
    @State private var editingQuietHours = false

    var body: some View {
        Section {
            Toggle(isOn: Binding(
                get: { settings.dnd },
                set: { value in update { $0.dnd = value } }
            )) {
                SettingsRowLabel(title: NativeText("勿扰", "Do Not Disturb"), icon: "moon")
            }
            .accessibilityIdentifier("settings.dnd")
            Button { editingQuietHours = true } label: {
                SettingsRowLabel(title: NativeText("夜间安静", "Quiet hours"), icon: "bed.double",
                                 value: "\(settings.quietStart) – \(settings.quietEnd)")
            }
            .accessibilityIdentifier("settings.quiet")
        }
        .onAppear { settings = ProactiveSettingsStore.shared.settings() }
        .sheet(isPresented: $editingQuietHours) {
            QuietHoursSheet(
                start: Self.date(settings.quietStart),
                end: Self.date(settings.quietEnd)
            ) { start, end in
                update {
                    $0.quietStart = Self.text(start)
                    $0.quietEnd = Self.text(end)
                }
            }
            .presentationDetents([.height(300)])
            .presentationDragIndicator(.visible)
        }
    }

    private func update(_ change: (inout ProactiveSettings) -> Void) {
        var next = settings
        change(&next)
        ProactiveSettingsStore.shared.save(next)
        settings = ProactiveSettingsStore.shared.settings()
        Task { await ChatModel.shared.botRuntime?.applyProactiveSettingsChange() }
    }

    /// `HH:mm` → today's date at that time, for the picker.
    static func date(_ text: String) -> Date {
        let parts = text.split(separator: ":").compactMap { Int($0) }
        var components = Calendar.current.dateComponents([.year, .month, .day], from: Date())
        components.hour = parts.first ?? 0
        components.minute = parts.count > 1 ? parts[1] : 0
        return Calendar.current.date(from: components) ?? Date()
    }

    static func text(_ date: Date) -> String {
        let c = Calendar.current.dateComponents([.hour, .minute], from: date)
        return String(format: "%02d:%02d", c.hour ?? 0, c.minute ?? 0)
    }
}

/// Bottom sheet: the start and end of 夜间安静.
private struct QuietHoursSheet: View {
    @State var start: Date
    @State var end: Date
    let onDone: (Date, Date) -> Void
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            Form {
                DatePicker(NativeText("开始", "From"), selection: $start, displayedComponents: .hourAndMinute)
                    .accessibilityIdentifier("settings.quiet.start")
                DatePicker(NativeText("结束", "To"), selection: $end, displayedComponents: .hourAndMinute)
                    .accessibilityIdentifier("settings.quiet.end")
            }
            .navigationTitle(NativeText("夜间安静", "Quiet hours"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(NativeText("取消", "Cancel")) { dismiss() }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button(NativeText("完成", "Done")) {
                        onDone(start, end)
                        dismiss()
                    }
                }
            }
        }
    }
}
