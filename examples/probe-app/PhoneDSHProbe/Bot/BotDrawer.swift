// SPDX-License-Identifier: MIT

import Foundation
import PhoneDSH
import PhoneDSHBot
import SwiftUI

/// The App-side write surface the drawer needs. Reading always comes from the
/// one `BotRosterModel`; this only names the mutations so the capture fixtures
/// and the production hub can wire the same view to different hosts.
struct BotDrawerActions {
    var select: (String) -> Void = { _ in }
    var create: (String, BotFishColor, BotFishHairstyle) async throws -> BotProfile = { _, _, _ in
        throw BotDrawerError.unavailable
    }
    var rename: (String, String) async throws -> Void = { _, _ in }
    var setMain: (String) async -> Void = { _ in }
    var setHidden: (String, Bool) async -> Void = { _, _ in }
    var delete: (String) async throws -> Void = { _ in }
    var appearance: (String) -> Void = { _ in }
    var manage: () -> Void = {}
    var retry: () -> Void = {}
    var close: () -> Void = {}
}

enum BotDrawerError: LocalizedError {
    case unavailable

    var errorDescription: String? {
        switch self {
        case .unavailable: return "Bot 运行时还没有准备好。"
        }
    }
}

enum BotAddValidation {
    static let maxNameLength = 60

    static func trimmed(_ name: String) -> String {
        name.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    /// Matches `BotProfileStore.validateName`: UTF-16 units, like dsh-bot's
    /// record limit, not grapheme clusters. The dialogs never render this
    /// text; it only decides whether 创建 can submit and backs the model-layer
    /// conformance check.
    static func problem(for name: String) -> String? {
        let value = trimmed(name)
        if value.isEmpty { return "名称不能为空。" }
        if value.utf16.count > maxNameLength {
            return "名称最多 \(maxNameLength) 个字符，当前 \(value.utf16.count) 个。"
        }
        return nil
    }

    /// Caps editable text at the record limit without splitting a grapheme
    /// cluster (emoji sequences, combining marks). The name dialogs call this
    /// from `onChange` and for their initial values, so typing and paste both
    /// pass through the same cap and the field cannot keep a too-long value.
    static func capped(_ name: String) -> String {
        guard name.utf16.count > maxNameLength else { return name }
        var result = ""
        var units = 0
        for character in name {
            let width = character.utf16.count
            guard units + width <= maxNameLength else { break }
            result.append(character)
            units += width
        }
        return result
    }
}

/// The drawer panel: same width, corners, scrim target and accessibility
/// contract as `SessionsDrawerPanel`. Only the content differs; NativeShell
/// owns the slide/scrim/persistent mechanics for both panels.
struct BotDrawerPanel: View {
    @Binding var isOpen: Bool
    var topInset: CGFloat
    var bottomInset: CGFloat = 0
    var isPersistent = false
    var width: CGFloat = 320
    var fullScreen = false
    var trailingSafeInset: CGFloat = 0
    var recessed = false
    var roster: BotRosterModel?
    var error: String?
    var actions = BotDrawerActions()
    var initiallyShowingAdd = false
    var initialAddName = ""
    @Environment(\.botFishPaused) private var parentFishPaused

    var body: some View {
        Group {
            if let roster {
                BotDrawer(roster: roster, topInset: topInset, bottomInset: bottomInset,
                          error: error, actions: resolvedActions,
                          trailingSafeInset: trailingSafeInset,
                          recessed: recessed,
                          initiallyShowingAdd: initiallyShowingAdd,
                          initialAddName: initialAddName)
            } else {
                BotDrawerLoading(topInset: topInset, bottomInset: bottomInset,
                                 error: error, trailingSafeInset: trailingSafeInset,
                                 recessed: recessed)
            }
        }
        .frame(width: width)
        .frame(maxHeight: .infinity)
        .background(recessed ? HomeSpec.recessedPage : HomeSpec.page)
        .clipShape(UnevenRoundedRectangle(topLeadingRadius: 0, bottomLeadingRadius: 0,
                                          bottomTrailingRadius: (isPersistent || fullScreen) ? 0 : 22,
                                          topTrailingRadius: (isPersistent || fullScreen) ? 0 : 22,
                                          style: .continuous))
        .accessibilityElement(children: .contain)
        .accessibilityLabel("Bot 列表")
        .accessibilityAddTraits(isPersistent ? [] : .isModal)
        .accessibilityAction(.escape) { close() }
        .accessibilityAction(named: Text("关闭 Bot 列表")) { close() }
        .accessibilityHint(isPersistent ? "" : "两指画 Z 或从转子里选「关闭 Bot 列表」都能收回。")
        .accessibilityIdentifier("bot.drawer.panel")
        // The panel remains mounted while slid off screen. Stop its avatar
        // timelines there, while preserving the app-wide pause conditions.
        .environment(\.botFishPaused, parentFishPaused || !isOpen)
        .trackDebugPage("bot_drawer_panel")
    }

    /// Drawer-owned closing stays inside the panel; the host may do extra work
    /// first (for example installing the selected Bot's page model).
    private var resolvedActions: BotDrawerActions {
        var value = actions
        let performClose = actions.close
        value.close = {
            performClose()
            guard !isPersistent else { return }
            withAnimation(.easeInOut(duration: 0.22)) { isOpen = false }
        }
        return value
    }

    private func close() {
        withAnimation(.easeInOut(duration: 0.22)) { isOpen = false }
    }
}

private struct BotDrawerLoading: View {
    var topInset: CGFloat
    var bottomInset: CGFloat
    var error: String?
    var trailingSafeInset: CGFloat = 0
    var recessed = false

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                Text("Bot")
                    .font(.system(size: 21, weight: .bold))
                    .foregroundStyle(HomeSpec.textPrimary)
                Spacer(minLength: 8)
            }
            .padding(.horizontal, HomeSpec.chromeInset)
            .padding(.top, topInset + 8)
            .padding(.bottom, 6)
            .frame(minHeight: 44)

            if let error {
                Text(error)
                    .font(.system(size: 13))
                    .foregroundStyle(BotUIPalette.danger)
                    .padding(.horizontal, HomeSpec.chromeInset)
            } else {
                HStack(spacing: 8) {
                    ProgressView().controlSize(.small)
                    Text(NativeText("正在连接 Bot…", "Connecting to Bot…"))
                        .font(.system(size: 13))
                        .foregroundStyle(HomeSpec.textSecondary)
                }
                .padding(.horizontal, HomeSpec.chromeInset)
            }
            Spacer(minLength: 0)
        }
        .padding(.trailing, trailingSafeInset)
        .padding(.bottom, bottomInset + 24)
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
        .background(recessed ? HomeSpec.recessedPage : HomeSpec.page)
    }
}

/// The Bot rail. It consumes only `BotRosterModel` (visible entries, main
/// pointer, unread and live runtime states); no second roster or runtime state
/// lives here.
struct BotDrawer: View {
    @State private var roster: BotRosterModel
    var topInset: CGFloat
    var bottomInset: CGFloat
    var error: String?
    var actions: BotDrawerActions
    var trailingSafeInset: CGFloat
    var recessed: Bool

    @State private var showingAdd = false
    @State private var hiddenExpanded = false
    @State private var renameEntry: BotRosterEntry?
    @State private var renameText = ""
    @State private var deleteEntry: BotRosterEntry?
    @State private var actionError: String?
    @State private var deleting = false
    /// One shared clock for every row's `· N 分钟` suffix. It only ticks while
    /// a Bot is running, at half-minute granularity so a boundary cannot lag
    /// by more than half a minute.
    @State private var statusNow = BotActivityLineState.now

    init(roster: BotRosterModel, topInset: CGFloat, bottomInset: CGFloat,
         error: String? = nil, actions: BotDrawerActions = BotDrawerActions(),
         trailingSafeInset: CGFloat = 0, recessed: Bool = false,
         initiallyShowingAdd: Bool = false, initialAddName: String = "") {
        _roster = State(initialValue: roster)
        self.topInset = topInset
        self.bottomInset = bottomInset
        self.error = error
        self.actions = actions
        self.trailingSafeInset = trailingSafeInset
        self.recessed = recessed
        _showingAdd = State(initialValue: initiallyShowingAdd)
        _addInitialName = State(initialValue: initialAddName)
    }

    @State private var addInitialName = ""

    private var visibleEntries: [BotRosterEntry] { roster.visibleEntries }
    private var hiddenEntries: [BotRosterEntry] { roster.entries.filter(\.isHidden) }
    private var lastBot: Bool { roster.bots.count <= 1 }

    var body: some View {
        VStack(spacing: 0) {
            header
                .padding(.top, topInset)
            ScrollView {
                VStack(alignment: .leading, spacing: 0) {
                    if let message = error ?? roster.loadError ?? roster.actionError ?? actionError {
                        errorRow(message)
                    }
                    botRows
                    if visibleEntries.isEmpty {
                        Text(NativeText("还没有 Bot。点右上角的「+」创建一个。", "No Bots yet. Tap “+” above to create one."))
                            .font(.system(size: 13))
                            .foregroundStyle(HomeSpec.textPlaceholder)
                            .padding(.horizontal, HomeSpec.chromeInset)
                            .padding(.top, 16)
                    }
                    if !hiddenEntries.isEmpty {
                        hiddenSection
                    }
                }
                .padding(.top, 4)
                .padding(.bottom, bottomInset + 24)
            }
            .scrollIndicators(.hidden)
        }
        .padding(.trailing, trailingSafeInset)
        .background(recessed ? HomeSpec.recessedPage : HomeSpec.page)
        .task { await roster.refresh() }
        .task(id: roster.anyBotRunning) {
            guard roster.anyBotRunning else { return }
            while !Task.isCancelled {
                try? await Task.sleep(for: .seconds(30))
                guard !Task.isCancelled else { return }
                statusNow = BotActivityLineState.now
            }
        }
        .sheet(isPresented: $showingAdd) {
            BotAddDialog(actions: actions, initialName: addInitialName)
        }
        .alert("给 Bot 改名", isPresented: renameBinding) {
            TextField("名称", text: $renameText)
                .onChange(of: renameText) { _, new in
                    let capped = BotAddValidation.capped(new)
                    if capped != new { renameText = capped }
                }
            Button("取消", role: .cancel) { renameEntry = nil }
            Button("保存") { performRename() }
        }
        .alert(deleteEntry.map { "删除「\($0.name)」？" } ?? "",
               isPresented: deleteBinding) {
            Button("取消", role: .cancel) { deleteEntry = nil }
            Button("删除", role: .destructive) { performDelete() }
        } message: {
            Text("删除会中止运行、拒绝待审批、撤销授权、归档会话，并清除这个 Bot 的记忆、例行任务和待处理消息，无法撤销。")
        }
        .trackDebugPage("bot_drawer")
    }

    private var header: some View {
        HStack(spacing: 0) {
            Text("Bot")
                .font(.system(size: 21, weight: .bold))
                .foregroundStyle(HomeSpec.textPrimary)
            Spacer(minLength: 8)
            Button {
                addInitialName = ""
                showingAdd = true
            } label: {
                Image(systemName: "plus")
                    .font(.system(size: 17, weight: .semibold))
                    .foregroundStyle(HomeSpec.textPrimary)
                    .frame(width: 36, height: 36)
                    .background(recessed ? HomeSpec.recessedCard : HomeSpec.surface, in: Circle())
                    .overlay(Circle().strokeBorder(HomeSpec.borderList, lineWidth: 0.5))
                    .homeFloatingShadow()
                    .frame(width: 44, height: 44)
                    .contentShape(Circle())
            }
            .buttonStyle(.plain)
            .hoverEffectDisabled()
            .accessibilityLabel(NativeText("添加 Bot", "Add Bot"))
            .accessibilityIdentifier("bot.drawer.add")
        }
        .padding(.leading, HomeSpec.chromeInset)
        .padding(.trailing, 8)
        .padding(.top, 8)
        .padding(.bottom, 6)
        .frame(minHeight: 44)
    }

    private func errorRow(_ message: String) -> some View {
        HStack(alignment: .firstTextBaseline, spacing: 8) {
            Text(message)
                .font(.system(size: 13))
                .foregroundStyle(BotUIPalette.danger)
                .lineLimit(3)
            Spacer(minLength: 8)
            Button("重试") {
                actionError = nil
                roster.loadError = nil
                actions.retry()
                Task { await roster.refresh() }
            }
            .font(.system(size: 14, weight: .medium))
            .foregroundStyle(HomeSpec.textPrimary)
        }
        .padding(.horizontal, HomeSpec.chromeInset)
        .padding(.top, 12)
    }

    private var botRows: some View {
        LazyVStack(spacing: 2) {
            ForEach(visibleEntries) { entry in
                botRowWithMenu(entry)
            }
        }
        .padding(.horizontal, 8)
        .padding(.top, 8)
    }

    private var hiddenSection: some View {
        VStack(alignment: .leading, spacing: 2) {
            Button {
                withAnimation(.easeOut(duration: 0.18)) {
                    hiddenExpanded.toggle()
                }
            } label: {
                HStack(spacing: 6) {
                    Image(systemName: "chevron.right")
                        .font(.system(size: 11, weight: .semibold))
                        .foregroundStyle(HomeSpec.textPlaceholder)
                        .rotationEffect(.degrees(hiddenExpanded ? 90 : 0))
                    Text(String(format: NativeText("已隐藏（%d）", "Hidden (%d)"), hiddenEntries.count))
                        .font(.system(size: 13, weight: .medium))
                        .foregroundStyle(HomeSpec.textSecondary)
                    Spacer(minLength: 4)
                }
                .padding(.horizontal, 12)
                .frame(height: 36)
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityIdentifier("bot.drawer.hidden.toggle")

            if hiddenExpanded {
                LazyVStack(spacing: 2) {
                    ForEach(hiddenEntries) { entry in
                        botRowWithMenu(entry)
                            .opacity(0.72)
                    }
                }
            }
        }
        .padding(.horizontal, 8)
        .padding(.top, 12)
    }

    private func botRowWithMenu(_ entry: BotRosterEntry) -> some View {
        BotDrawerRow(entry: entry,
                     selected: roster.selectedBotID == entry.id,
                     recessed: recessed,
                     now: statusNow,
                     onSelect: { select(entry) })
            .contextMenu {
                BotRowMenuContent(entry: entry, isLastBot: lastBot,
                                  onRename: { beginRename(entry) },
                                  onAppearance: { actions.appearance(entry.id) },
                                  onSetMain: { Task { await actions.setMain(entry.id) } },
                                  onSetHidden: { Task { await actions.setHidden(entry.id, !entry.isHidden) } },
                                  onDelete: { deleteEntry = entry })
            }
    }

    private func select(_ entry: BotRosterEntry) {
        var transaction = Transaction()
        transaction.disablesAnimations = true
        withTransaction(transaction) {
            actions.select(entry.id)
        }
        actions.close()
    }

    private func beginRename(_ entry: BotRosterEntry) {
        renameText = BotAddValidation.capped(entry.name)
        renameEntry = entry
    }

    private func performRename() {
        guard let entry = renameEntry else { return }
        let name = BotAddValidation.trimmed(renameText)
        renameEntry = nil
        guard let problem = BotAddValidation.problem(for: name) else {
            Task {
                do { try await actions.rename(entry.id, name) }
                catch { actionError = "改名失败：\(error.localizedDescription)" }
            }
            return
        }
        actionError = problem
    }

    private func performDelete() {
        guard let entry = deleteEntry else { return }
        deleteEntry = nil
        deleting = true
        Task {
            do {
                try await actions.delete(entry.id)
                actionError = nil
            } catch {
                actionError = deleteFailureText(error)
            }
            deleting = false
        }
    }

    private var renameBinding: Binding<Bool> {
        Binding(get: { renameEntry != nil }, set: { if !$0 { renameEntry = nil } })
    }

    private var deleteBinding: Binding<Bool> {
        Binding(get: { deleteEntry != nil }, set: { if !$0 { deleteEntry = nil } })
    }
}

/// Desktop sidebar-style status badges, projected from this Bot's existing
/// roster snapshot. No polling or second execution state is owned by the UI.
private enum BotListBadge: Equatable {
    case thinking, working, streaming, waiting, sleeping, done, unread

    init?(_ entry: BotRosterEntry) {
        if entry.pendingApprovalCount > 0 || entry.fishState == .alerting {
            self = .waiting
        } else if entry.isRunning {
            switch entry.activity?.status {
            case .toolRunning: self = .working
            case .streaming: self = .streaming
            case .thinking: self = .thinking
            case nil:
                switch entry.fishState {
                case .working: self = .working
                case .speaking, .streaming: self = .streaming
                default: self = .thinking
                }
            }
        } else if entry.fishState == .done {
            self = .done
        } else if entry.unreadCount > 0 {
            self = .unread
        } else if entry.fishState == .sleeping {
            self = .sleeping
        } else {
            return nil
        }
    }

    var symbol: String {
        switch self {
        case .thinking: "ellipsis"
        case .working: "wrench.fill"
        case .streaming: "waveform"
        case .waiting: "exclamationmark"
        case .sleeping: "moon.zzz.fill"
        case .done: "checkmark"
        case .unread: "circle.fill"
        }
    }

    var label: String {
        switch self {
        case .thinking: "思考中"
        case .working: "执行工具中"
        case .streaming: "回复中"
        case .waiting: "等待确认"
        case .sleeping: "休息中"
        case .done: "已完成"
        case .unread: "有未读消息"
        }
    }
}

/// Shared by the drawer and management list. Keep the existing standard
/// small-avatar animation budget and lifecycle/reaction, including reduce
/// motion, low-power and off-screen pausing inside BotFishView.
private struct BotListAvatar: View {
    let entry: BotRosterEntry
    var size: CGFloat = 38

    var body: some View {
        let theme = BotCardTheme(appearance: entry.appearance)
        let hardwareSpec = HardwareAvatarSpec.forBot(botID: entry.id, botName: entry.name)
        Group {
            if let hardwareSpec {
                HardwareAvatarView(spec: hardwareSpec, size: size, circular: true)
            } else {
                BotFishView(state: entry.fishState, size: size, appearance: entry.appearance,
                            crowned: entry.isMainBot, reaction: entry.reaction)
            }
        }
            .overlay(alignment: .bottomTrailing) {
                if let badge = BotListBadge(entry) {
                    Image(systemName: badge.symbol)
                        .font(.system(size: 8, weight: .bold))
                        .foregroundStyle(theme.buttonInk)
                        .frame(width: 15, height: 15)
                        .background(badge == .waiting ? NativeParityTokens.warning : theme.accent, in: Circle())
                        .overlay(Circle().strokeBorder(HomeSpec.page, lineWidth: 1.5))
                        .offset(x: 2, y: 2)
                }
            }
            .accessibilityHidden(true)
    }
}

private struct BotDrawerRow: View {
    let entry: BotRosterEntry
    let selected: Bool
    var recessed: Bool = false
    /// The drawer's shared clock, used only for the `· N 分钟` suffix.
    let now: Int64
    let onSelect: () -> Void

    private var statusText: String {
        if entry.pendingApprovalCount > 0 {
            return "\(entry.pendingApprovalCount) 项待审批"
        }
        if entry.isRunning {
            // Same detail, fallback phrase and minute suffix as the chat line;
            // only the rotation is chat-only.
            if let activity = entry.activity {
                return BotActivityPhrases.drawerStatusText(for: activity, now: now)
            }
            switch entry.fishState {
            case .thinking: return "思考中"
            case .working: return "执行工具中"
            case .speaking, .streaming: return "回复中"
            case .alerting: return "等待确认"
            case .sleeping: return "休息中"
            default: return "运行中"
            }
        }
        if let badge = BotListBadge(entry), badge != .unread { return badge.label }
        if let last = entry.lastMessageAt {
            return BotUIFormat.relativeTime(milliseconds: last)
        }
        return "还没有消息"
    }

    private var statusColor: Color {
        entry.pendingApprovalCount > 0 ? NativeParityTokens.warning : HomeSpec.textSecondary
    }

    var body: some View {
        Button(action: onSelect) {
            HStack(spacing: 10) {
                BotListAvatar(entry: entry)
                VStack(alignment: .leading, spacing: 2) {
                    Text(entry.name)
                        .font(.system(size: 15, weight: .semibold))
                        .foregroundStyle(HomeSpec.textPrimary)
                        .lineLimit(1)
                        .truncationMode(.tail)
                    Text(statusText)
                        .font(.system(size: 12.5))
                        .foregroundStyle(statusColor)
                        .lineLimit(1)
                        .truncationMode(.tail)
                }
                Spacer(minLength: 4)
                if entry.unreadCount > 0 {
                    Text(entry.unreadCount > 99 ? "99+" : "\(entry.unreadCount)")
                        .font(.system(size: 11, weight: .semibold).monospacedDigit())
                        .foregroundStyle(HomeSpec.primaryButtonInk)
                        .padding(.horizontal, 6)
                        .frame(minWidth: 20, minHeight: 20)
                        .background(NativeParityTokens.error, in: Capsule())
                        .accessibilityLabel("\(entry.unreadCount) 条未读")
                        .accessibilityIdentifier("bot.drawer.unread.\(entry.id)")
                }
            }
            .padding(.horizontal, 10)
            .frame(height: 60)
            .background(selected ? (recessed ? HomeSpec.recessedCard : HomeSpec.userBubble) : Color.clear,
                        in: RoundedRectangle(cornerRadius: 16, style: .continuous))
            .overlay(
                RoundedRectangle(cornerRadius: 16, style: .continuous)
                    .strokeBorder(selected && recessed ? HomeSpec.borderList : Color.clear, lineWidth: 0.5)
            )
            .shadow(color: selected && recessed ? .black.opacity(0.05) : .clear, radius: 5, y: 2)
            .contentShape(Rectangle())
        }
        .buttonStyle(BotDrawerRowStyle(radius: 16))
        .accessibilityLabel(accessibilityText)
        .accessibilityAddTraits(selected ? .isSelected : [])
        .accessibilityIdentifier("bot.drawer.row.\(entry.id)")
    }

    private var accessibilityText: String {
        var parts = [entry.name]
        if entry.isMainBot { parts.append("主 Bot") }
        parts.append(statusText)
        if entry.unreadCount > 0 { parts.append("\(entry.unreadCount) 条未读") }
        return parts.joined(separator: "，")
    }
}

/// One context menu shared by the drawer row and the management list.
struct BotRowMenuContent: View {
    let entry: BotRosterEntry
    let isLastBot: Bool
    let onRename: () -> Void
    let onAppearance: () -> Void
    let onSetMain: () -> Void
    let onSetHidden: () -> Void
    let onDelete: () -> Void

    var body: some View {
        Button(NativeText("改名", "Rename"), systemImage: "pencil", action: onRename)
        Button(NativeText("外观", "Appearance"), systemImage: "paintpalette", action: onAppearance)
        if !entry.isMainBot {
            Button(NativeText("设为主 Bot", "Set as main Bot"), systemImage: "crown", action: onSetMain)
        }
        Button(entry.isHidden ? NativeText("取消隐藏", "Unhide") : NativeText("隐藏", "Hide"),
               systemImage: entry.isHidden ? "eye" : "eye.slash",
               action: onSetHidden)
        Divider()
        if isLastBot {
            Text(NativeText("这是最后一个 Bot，不能删除。", "This is the last Bot and cannot be deleted."))
        } else {
            Button(NativeText("删除 Bot", "Delete Bot"), systemImage: "trash", role: .destructive, action: onDelete)
        }
    }
}

/// The management list reached from the drawer's “…” control. It is the only
/// place hidden Bots remain visible; every action is real record mutation.
struct BotManageList: View {
    @State private var roster: BotRosterModel
    var actions: BotDrawerActions
    @Environment(\.dismiss) private var dismiss

    @State private var renameEntry: BotRosterEntry?
    @State private var renameText = ""
    @State private var deleteEntry: BotRosterEntry?
    @State private var actionError: String?
    @State private var deleting = false

    init(roster: BotRosterModel, actions: BotDrawerActions = BotDrawerActions()) {
        _roster = State(initialValue: roster)
        self.actions = actions
    }

    private var lastBot: Bool { roster.bots.count <= 1 }

    var body: some View {
        NavigationStack {
            List {
                Section {
                    ForEach(roster.entries) { entry in
                        manageRow(entry)
                    }
                } header: {
                    Text("全部 Bot")
                }

                if let message = roster.actionError ?? actionError {
                    Section {
                        Label(message, systemImage: "exclamationmark.triangle")
                            .font(.system(size: 14))
                            .foregroundStyle(BotUIPalette.danger)
                            .accessibilityIdentifier("bot.manage.error")
                    }
                }
            }
            .homeGroupedList()
            .navigationTitle("管理 Bot")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button { dismiss() } label: {
                        Image(systemName: "checkmark")
                    }
                    .accessibilityLabel("完成")
                }
            }
            .alert("给 Bot 改名", isPresented: renameBinding) {
                TextField("名称", text: $renameText)
                    .onChange(of: renameText) { _, new in
                        let capped = BotAddValidation.capped(new)
                        if capped != new { renameText = capped }
                    }
                Button("取消", role: .cancel) { renameEntry = nil }
                Button("保存") { performRename() }
            }
            .alert(deleteEntry.map { "删除「\($0.name)」？" } ?? "",
                   isPresented: deleteBinding) {
                Button("取消", role: .cancel) { deleteEntry = nil }
                Button("删除", role: .destructive) { performDelete() }
            } message: {
                Text("删除会中止运行、拒绝待审批、撤销授权、归档会话，并清除这个 Bot 的记忆、例行任务和待处理消息，无法撤销。")
            }
        }
        .trackDebugPage("bot_manage_list")
    }

    private func manageRow(_ entry: BotRosterEntry) -> some View {
        HStack(spacing: 12) {
            BotListAvatar(entry: entry, size: 36)
            VStack(alignment: .leading, spacing: 2) {
                HStack(spacing: 6) {
                    Text(entry.name)
                        .font(.system(size: 15, weight: .semibold))
                        .foregroundStyle(HomeSpec.textPrimary)
                        .lineLimit(1)
                    if entry.isMainBot {
                        Image(systemName: "crown.fill")
                            .font(.system(size: 11))
                            .foregroundStyle(NativeParityTokens.warning)
                            .accessibilityLabel("主 Bot")
                    }
                    if entry.isHidden {
                        Text("已隐藏")
                            .font(.system(size: 11, weight: .medium))
                            .foregroundStyle(HomeSpec.textSecondary)
                            .padding(.horizontal, 6)
                            .frame(height: 18)
                            .background(HomeSpec.userBubble, in: Capsule())
                    }
                }
                if let badge = BotListBadge(entry) {
                    Text(badge.label)
                        .font(.system(size: 12, weight: .medium))
                        .foregroundStyle(badge == .waiting ? NativeParityTokens.warning : HomeSpec.textSecondary)
                }
                Text(entry.description.isEmpty ? "还没有描述" : entry.description)
                    .font(.system(size: 12.5))
                    .foregroundStyle(HomeSpec.textSecondary)
                    .lineLimit(2)
                    .fixedSize(horizontal: false, vertical: true)
            }
            Spacer(minLength: 4)
            Menu {
                BotRowMenuContent(entry: entry, isLastBot: lastBot,
                                  onRename: {
                                      renameText = BotAddValidation.capped(entry.name)
                                      renameEntry = entry
                                  },
                                  onAppearance: { openAppearance(entry) },
                                  onSetMain: { Task { await actions.setMain(entry.id) } },
                                  onSetHidden: { Task { await actions.setHidden(entry.id, !entry.isHidden) } },
                                  onDelete: { deleteEntry = entry })
            } label: {
                Image(systemName: "ellipsis")
                    .font(.system(size: 16, weight: .semibold))
                    .foregroundStyle(HomeSpec.textSecondary)
                    .frame(width: 44, height: 44)
                    .contentShape(Circle())
                    .contentShape(.contextMenuPreview, Circle())
            }
            .buttonStyle(.plain)
            .hoverEffectDisabled()
            .accessibilityLabel("\(entry.name) 的操作")
            .accessibilityIdentifier("bot.manage.menu.\(entry.id)")
        }
        .contentShape(Rectangle())
        .accessibilityIdentifier("bot.manage.row.\(entry.id)")
    }

    private func openAppearance(_ entry: BotRosterEntry) {
        actions.appearance(entry.id)
        dismiss()
    }

    private func performRename() {
        guard let entry = renameEntry else { return }
        let name = BotAddValidation.trimmed(renameText)
        renameEntry = nil
        guard let problem = BotAddValidation.problem(for: name) else {
            Task {
                do { try await actions.rename(entry.id, name) }
                catch { actionError = "改名失败：\(error.localizedDescription)" }
            }
            return
        }
        actionError = problem
    }

    private func performDelete() {
        guard let entry = deleteEntry else { return }
        deleteEntry = nil
        deleting = true
        Task {
            do {
                try await actions.delete(entry.id)
                actionError = nil
            } catch {
                actionError = deleteFailureText(error)
            }
            deleting = false
        }
    }

    private var renameBinding: Binding<Bool> {
        Binding(get: { renameEntry != nil }, set: { if !$0 { renameEntry = nil } })
    }

    private var deleteBinding: Binding<Bool> {
        Binding(get: { deleteEntry != nil }, set: { if !$0 { deleteEntry = nil } })
    }
}

/// The add-Bot dialog: name plus the same hairstyle/colour picker as the info
/// page. The field caps itself at 60 UTF-16 units while typing; a trimmed
/// non-empty name enables 创建. No validation text is rendered below it.
struct BotAddDialog: View {
    var actions: BotDrawerActions
    @Environment(\.dismiss) private var dismiss

    @State private var name: String
    @State private var color: BotFishColor = BotFishAppearance.classic.color
    @State private var hairstyle: BotFishHairstyle = .long
    @State private var saving = false
    @State private var error: String?

    init(actions: BotDrawerActions, initialName: String = "") {
        self.actions = actions
        _name = State(initialValue: BotAddValidation.capped(initialName))
    }

    private var validationProblem: String? {
        BotAddValidation.problem(for: name)
    }

    private var draftAppearance: BotFishAppearance {
        BotFishAppearance(color: color, hairstyle: hairstyle,
                          autoColor: false, autoHairstyle: false)
    }

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 18) {
                    BotFishView(state: .idle, size: 104, appearance: draftAppearance)
                        .frame(maxWidth: .infinity)
                        .accessibilityLabel("新 Bot 预览，\(color.displayName)，\(hairstyle.displayName)")

                    VStack(alignment: .leading, spacing: 6) {
                        Text("名字")
                            .font(.system(size: 13))
                            .foregroundStyle(HomeSpec.textSecondary)
                        TextField("给这个 Bot 取个名字", text: $name)
                            .onChange(of: name) { _, new in
                                let capped = BotAddValidation.capped(new)
                                if capped != new { name = capped }
                            }
                            .font(.system(size: HomeSpec.bodySize))
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                            .padding(.leading, 12)
                            .padding(.trailing, 48)
                            .frame(height: 48)
                            .background(HomeSpec.surface, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                            .overlay(RoundedRectangle(cornerRadius: 12, style: .continuous)
                                .strokeBorder(HomeSpec.borderList, lineWidth: 0.5))
                            .accessibilityIdentifier("bot.add.name")
                            .overlay(alignment: .trailing) {
                                if !name.isEmpty {
                                    Button {
                                        name = ""
                                    } label: {
                                        Image(systemName: "xmark.circle.fill")
                                            .font(.system(size: 16))
                                            .foregroundStyle(HomeSpec.textTertiary)
                                            .frame(width: 44, height: 44)
                                            .contentShape(Rectangle())
                                    }
                                    .buttonStyle(.plain)
                                    .accessibilityLabel("清除名字")
                                    .accessibilityIdentifier("bot.add.name.clear")
                                    .padding(.trailing, 2)
                                }
                            }
                    }

                    BotAppearancePicker(
                        appearance: draftAppearance,
                        showsPreview: false,
                        identifierPrefix: "bot.add.appearance",
                        onSelectColor: { color = $0 },
                        onSelectHairstyle: { hairstyle = $0 })

                    if let error {
                        Label(error, systemImage: "exclamationmark.triangle")
                            .font(.system(size: 13))
                            .foregroundStyle(BotUIPalette.danger)
                            .accessibilityIdentifier("bot.add.error")
                    }
                }
                .padding(HomeSpec.contentInset)
            }
            .background(HomeSpec.page)
            .navigationTitle("添加 Bot")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button { dismiss() } label: {
                        Image(systemName: "xmark")
                    }
                    .accessibilityLabel("取消")
                    .accessibilityIdentifier("bot.add.cancel")
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button { submit() } label: {
                        if saving {
                            ProgressView()
                                .controlSize(.small)
                        } else {
                            Image(systemName: "checkmark")
                        }
                    }
                    .disabled(validationProblem != nil || saving)
                    .accessibilityLabel(saving ? "创建中…" : "创建")
                    .accessibilityIdentifier("bot.add.create")
                }
            }
        }
        .trackDebugPage("bot_add_dialog")
    }

    private func submit() {
        guard validationProblem == nil, !saving else { return }
        let trimmed = BotAddValidation.trimmed(name)
        saving = true
        error = nil
        Task {
            do {
                let created = try await actions.create(trimmed, color, hairstyle)
                saving = false
                dismiss()
                actions.select(created.id)
                actions.close()
            } catch {
                self.error = "创建失败：\(error.localizedDescription)"
                saving = false
            }
        }
    }
}

private func deleteFailureText(_ error: Error) -> String {
    if let profileError = error as? BotProfileStoreError {
        switch profileError {
        case .lastBot: return "这是最后一个 Bot，不能删除。"
        case .unknownBot: return "这个 Bot 已经不存在。"
        default: return profileError.description
        }
    }
    if let failure = error as? BotDeletionFailure { return failure.description }
    return "删除失败：\(error.localizedDescription)"
}


/// Same pressed states as the session drawer, local so the Bot capture target
/// does not need to compile the whole HomeDrawer/DSH management stack.
private struct BotDrawerPillStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .overlay(Capsule().fill(Color.black.opacity(configuration.isPressed ? 0.06 : 0)))
            .animation(.easeOut(duration: 0.12), value: configuration.isPressed)
    }
}

private struct BotDrawerRowStyle: ButtonStyle {
    var radius: CGFloat

    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .background(
                RoundedRectangle(cornerRadius: radius, style: .continuous)
                    .fill(HomeSpec.userBubble.opacity(configuration.isPressed ? 0.7 : 0)))
            .animation(.easeOut(duration: 0.12), value: configuration.isPressed)
    }
}
