// SPDX-License-Identifier: MIT

import Foundation
import PhoneDSH
import PhoneDSHBot
import ProbeKit
import SwiftUI

// Production entry for the Bot conversation. ChatModel owns the single
// BotRuntimeComposition (shared MCP runtime, HTTP server and outbox); this hub
// owns the selected-Bot page models and their per-Bot caches.

@MainActor
@Observable
final class BotProductionHub {
    /// The Bot page and the Bot drawer are siblings in NativeShell; both read
    /// this one hub so the selected Bot, page model and composition stay one
    /// authority.
    static let shared = BotProductionHub()

    private(set) var roster: BotRosterModel?
    private(set) var composition: BotRuntimeComposition?
    private(set) var chatModels: [String: BotChatModel] = [:]
    private(set) var infoModels: [String: BotInfoModel] = [:]
    private(set) var profileCenters: [String: BotProfileCenter] = [:]
    private(set) var selectedID: String?
    var error: String?
    private(set) var connecting = false
    private var retrying = false
    private var selectionWatch: Task<Void, Never>?
    /// Monotonic last-tap-wins fence for Bot switches: a hydration that
    /// finishes after a newer tap must not publish its rows on the wrong page.
    private var selectionGeneration: UInt64 = 0
    private var selectionHydrationTask: Task<Void, Never>?
    /// One in-flight local hydration per Bot, so repeated taps share it.
    private var localHydrationTasks: [String: Task<Void, Error>] = [:]
    private var currentChat: ChatModel?
    private var pendingDeepLink: URL?
    /// A routine-due notification asks the page to present routine rows. The
    /// page owns the sheet; the hub only publishes the request so a cold launch
    /// can wait for the Bot page to mount.
    var pendingInfo: BotInfoPresentationRequest?
    /// Mirrors the Bot page's tab/scene visibility. The 500ms selection watch
    /// is UI-only polling; it stops while the page is hidden and resyncs
    /// immediately when the page becomes visible.
    private var pageActive = true

    var selectedBotID: String? { roster?.selectedBotID ?? selectedID }
    var chatModel: BotChatModel? { selectedID.flatMap { chatModels[$0] } }
    var infoModel: BotInfoModel? { selectedID.flatMap { infoModels[$0] } }
    var selectedIsMainBot: Bool { roster?.selectedIsMainBot ?? false }
    var entries: [BotRosterEntry] { roster?.entries ?? [] }
    var visibleEntries: [BotRosterEntry] { roster?.visibleEntries ?? [] }
    var mainBotID: String? { roster?.mainBotID }

    func appearance(for botID: String) -> BotFishAppearance? {
        roster?.appearance(for: botID)
    }

    func connect(chat: ChatModel) async {
        guard composition == nil, !connecting else { return }
        connecting = true
        defer { connecting = false }
        error = nil
        currentChat = chat
        // Phase A only: open the Bot store and roster and put the persisted
        // rows on screen. This never touches the host and never starts the
        // engine; the launch orchestrator owns the engine and the ReadySweep.
        guard let composition = await chat.prepareBotRuntimeAtLaunch() else {
            error = chat.botRuntimeIssue ?? BotRuntimeError.unavailable.errorDescription
            return
        }
        await adopt(composition)
    }

    private func adopt(_ composition: BotRuntimeComposition) async {
        let roster = composition.rosterModel
        self.composition = composition
        self.roster = roster
        // A saved, switched-on Xiaozhi access point reconnects at launch.
        XiaozhiAccessService.shared.activate()
        composition.onBotDeleted = { [weak self] botID in
            self?.dropCaches(botID)
            ChatModel.shared.withdrawExternalAdmissions(forDeletedBot: botID)
        }
        let initial = roster.selectedBotID
        if let initial {
            do { try await select(initial) }
            catch { self.error = "Bot 运行时读取失败：\(error.localizedDescription)" }
        }
        startSelectionWatch()
    }

    func retry(chat: ChatModel) async {
        guard !retrying else { return }
        retrying = true
        defer { retrying = false }
        error = nil
        // Normal recovery / engine start / engine restart reuses the already
        // prepared BotRuntimeComposition. Keep loaded chatModels, infoModels,
        // drafts and scroll position intact instead of flashing the page back
        // to the full-screen connecting state; only tear down and re-adopt when
        // no composition is loaded yet or the runtime replaced it.
        if let existing = composition {
            await chat.retryBotRuntime()
            if chat.botRuntime === existing {
                if selectedID == nil, let initial = roster?.selectedBotID {
                    do { try await select(initial) }
                    catch { self.error = "Bot 运行时读取失败：\(error.localizedDescription)" }
                } else {
                    await resyncSelectedBot()
                }
                return
            }
        } else {
            await chat.retryBotRuntime()
        }
        resetCaches()
        await connect(chat: chat)
    }

    private func resetCaches() {
        stopSelectionWatch()
        selectionGeneration &+= 1
        selectionHydrationTask?.cancel()
        selectionHydrationTask = nil
        for task in localHydrationTasks.values { task.cancel() }
        localHydrationTasks.removeAll()
        for model in chatModels.values { model.setPageActive(false) }
        composition = nil
        roster = nil
        selectedID = nil
        chatModels.removeAll()
        infoModels.removeAll()
        profileCenters.removeAll()
        connecting = false
    }

    /// Frame-1 synchronous Bot selection for sidebar taps and in-chat links.
    ///
    /// Updates `selectedID`, `roster.selectedBotID`, and (for a cold Bot) a
    /// lightweight shell `BotChatModel` seeded from the roster profile BEFORE
    /// any `await`, so the closing drawer immediately shows the target Bot's
    /// header/avatar and never lingers on the previous Bot. Local SQLite row
    /// hydration and Worker `unit.start` run asynchronously under a monotonic
    /// `selectionGeneration` last-tap-wins fence.
    func beginSelect(_ botID: String, deferHydrationForDrawerClose: Bool = false) {
        guard let composition, let roster else { return }
        guard let profile = roster.profile(for: botID) else { return }
        if selectedID == botID,
           let existing = chatModels[botID],
           !existing.loadingInitialRows,
           localHydrationTasks[botID] == nil {
            return
        }
        selectionGeneration &+= 1
        let generation = selectionGeneration
        selectionHydrationTask?.cancel()

        if let previous = selectedID, previous != botID {
            chatModels[previous]?.setPageActive(false)
        }
        let needsHydration = ensureShellModelIfNeeded(
            botID: botID, profile: profile, roster: roster, composition: composition)
        selectedID = botID
        error = nil
        roster.setSelectedOptimistically(botID)

        selectionHydrationTask = Task { @MainActor [weak self] in
            guard let self else { return }
            if deferHydrationForDrawerClose && needsHydration {
                // Keep MainActor free during the 0.28s drawer-close animation
                // (mirroring HomeDrawerSwitchPolicy).
                try? await Task.sleep(for: .milliseconds(280))
            }
            guard !Task.isCancelled, self.selectionGeneration == generation else { return }
            Task { @MainActor [weak roster] in
                await roster?.commitSelectionPersistence(botID)
            }
            if needsHydration {
                do {
                    try await self.hydrateLocalModel(botID: botID, composition: composition)
                } catch is CancellationError {
                    return
                } catch {
                    self.chatModels[botID]?.finishInitialLoadIfNeeded()
                    self.chatModels[botID]?.runtimeNotice = "加载会话失败：\(error.localizedDescription)"
                    ChatModel.appendDiagnostic(
                        "bot-select-hydrate bot=\(botID) failed: \(NativeLogRedaction.error(error))")
                }
            }
            guard !Task.isCancelled, self.selectionGeneration == generation else { return }
            composition.scheduleUnitStart(for: botID, reason: "selected") { [weak self] startError in
                guard let self, self.selectedID == botID else { return }
                self.chatModels[botID]?.runtimeNotice =
                    "连接 Bot 引擎失败：\(startError.localizedDescription)"
            }
        }
    }

    func select(_ botID: String) async throws {
        guard let composition, let roster else { throw BotRuntimeError.unavailable }
        guard let profile = roster.profile(for: botID) else {
            throw BotTeamHostError.botNotFound(botID)
        }
        if selectedID == botID,
           let existing = chatModels[botID],
           !existing.loadingInitialRows,
           localHydrationTasks[botID] == nil {
            return
        }
        DebugTelemetry.action("bot", "select", fields: ["bot_id": botID])
        selectionGeneration &+= 1
        let generation = selectionGeneration
        selectionHydrationTask?.cancel()
        selectionHydrationTask = nil

        if let previous = selectedID, previous != botID {
            chatModels[previous]?.setPageActive(false)
        }
        let needsHydration = ensureShellModelIfNeeded(
            botID: botID, profile: profile, roster: roster, composition: composition)
        selectedID = botID
        error = nil
        roster.setSelectedOptimistically(botID)

        if needsHydration {
            do {
                try await hydrateLocalModel(botID: botID, composition: composition)
            } catch {
                chatModels[botID]?.finishInitialLoadIfNeeded()
                throw error
            }
        }
        guard selectionGeneration == generation else { return }
        await roster.commitSelectionPersistence(botID)
        composition.scheduleUnitStart(for: botID, reason: "selected") { [weak self] startError in
            guard let self, self.selectedID == botID else { return }
            self.chatModels[botID]?.runtimeNotice =
                "连接 Bot 引擎失败：\(startError.localizedDescription)"
        }
    }

    /// Synchronously installs a lightweight shell `BotChatModel` +
    /// `BotProfileCenter` seeded from the in-memory roster profile when `botID`
    /// has not been loaded yet. Returns `true` when local durable hydration is
    /// still required.
    @discardableResult
    private func ensureShellModelIfNeeded(
        botID: String,
        profile: BotProfile,
        roster: BotRosterModel,
        composition: BotRuntimeComposition
    ) -> Bool {
        if let existing = chatModels[botID] {
            return existing.loadingInitialRows || localHydrationTasks[botID] != nil
        }
        let center = profileCenters[botID] ?? BotProfileCenter(
            botID: botID,
            store: composition.profileStore,
            legacyName: nil,
            fallbackName: profile.name,
            appearance: roster.appearance(for: botID) ?? .classic)
        let shell = BotChatModel(
            context: BotRuntimeContext(botID: botID, botName: profile.name),
            driver: nil,
            profileCenter: center,
            loadingInitialRows: true)
        shell.setMainBot(profile.id == roster.mainBotID)
        shell.onInteraction = { [weak composition] in
            composition?.noteInteraction(for: botID)
        }
        shell.modelProviderPromptProvider = {
            ModelProviderReadiness.liveSendPrompt(signedIn: TonoAccountSession.shared.hasSession)
        }
        shell.ensureDriverReady = { [weak self, weak composition] in
            guard let self, let composition else { return }
            try? await self.hydrateLocalModel(botID: botID, composition: composition)
        }
        profileCenters[botID] = center
        chatModels[botID] = shell
        return true
    }

    /// The chat model of a Bot without switching the page to it, connecting the hub to the app's
    /// Bot runtime first when needed (a device's voice turn arrives while another page is open).
    func chatModel(ensuring botID: String) async throws -> BotChatModel {
        // PLAN §2.9 I3: a board/BLE channel never starts the engine itself.
        // The voice admission is already durable, so this is only the wake
        // hand-off to the one orchestrator; it decides boot/resume/defer from
        // the foreground, residency and lease state. No local start, no poll.
        let chat = ChatModel.shared
        if !chat.isStarted {
            _ = await EngineLaunchOrchestrator.shared.wake(.boardWake, lease: nil)
        }
        if composition == nil { await connect(chat: chat) }
        guard chat.isStarted else { throw BotRuntimeError.unavailable }
        guard let composition, let roster else { throw BotRuntimeError.unavailable }
        guard roster.bots.contains(where: { $0.id == botID }) else { throw BotTeamHostError.botNotFound(botID) }
        // A Bot that is not on screen may have no running unit (after a relaunch only the selected
        // one starts): without it a send reaches no engine session. An existing unit is untouched.
        _ = try await composition.ensureUnit(for: botID, reason: "device-voice")
        if chatModels[botID] == nil { try await installModels(botID: botID, composition: composition) }
        guard let model = chatModels[botID] else { throw BotRuntimeError.unavailable }
        return model
    }

    /// Where an admitted `bot` request can go right now (external-admission.md §4).
    enum AdmissionTarget {
        /// The Bot's unit is running and its chat model is installed.
        case ready(BotChatModel)
        /// The Bot runtime, the unit or the page model is not up yet; nothing is started here.
        case waiting
        /// The loaded roster no longer has this Bot.
        case missing
    }

    /// Never starts the engine, the Bot runtime or a unit: a request for a Bot that is not
    /// running waits in the journal until that unit comes up on its own.
    func admissionTarget(for botID: String) -> AdmissionTarget {
        guard let composition, let roster, !roster.bots.isEmpty else { return .waiting }
        guard roster.bots.contains(where: { $0.id == botID }) else { return .missing }
        guard composition.unit(for: botID) != nil, let model = chatModels[botID] else {
            return .waiting
        }
        return .ready(model)
    }

    /// Reads a Bot's durable rows into its chat model now. The model's own feed is paused while
    /// the app is in the background, so a voice turn pulls the answer itself.
    func pullRows(for botID: String) async {
        guard let composition, let model = chatModels[botID],
              let unit = try? await composition.ensureUnit(for: botID, reason: "device-voice") else { return }
        let driver = await unit.rows.chatDriver()
        if let batch = try? await driver.watch(0) { model.apply(batch) }
    }

    /// A link names a Bot explicitly. A legacy `main` link resolves through
    /// the current main pointer; a link to a live Bot switches the page first.
    /// Row links go to the chat row; routine links present the routine list.
    func handleDeepLink(_ url: URL) -> Bool {
        guard let roster, let link = BotDeepLink(url: url),
              let target = BotMainPointerRouting.deepLinkBotID(link.botID, in: roster.roster) else {
            return false
        }
        if let routineID = link.routineID {
            Task {
                do {
                    if target != selectedID { try await select(target) }
                    pendingInfo = BotInfoPresentationRequest(
                        section: .routines, routineID: routineID)
                } catch {
                    self.error = "深链切换 Bot 失败：\(error.localizedDescription)"
                }
            }
            return true
        }
        if target == selectedID, let model = chatModels[target] {
            return model.openDeepLink(url)
        }
        pendingDeepLink = url
        Task {
            do { try await select(target) }
            catch { self.error = "深链切换 Bot 失败：\(error.localizedDescription)" }
            if let pending = pendingDeepLink {
                pendingDeepLink = nil
                _ = chatModels[target]?.openDeepLink(pending)
            }
        }
        return true
    }

    func deleteBot(_ botID: String) async throws {
        guard let composition else { throw BotRuntimeError.unavailable }
        DebugTelemetry.action("bot", "delete", fields: ["bot_id": botID])
        do {
            try await composition.deleteBot(botID)
            DebugTelemetry.result("bot", "delete", ok: true, fields: ["bot_id": botID])
        } catch {
            DebugTelemetry.result("bot", "delete", ok: false,
                                  error: error.localizedDescription, fields: ["bot_id": botID])
            throw error
        }
        dropCaches(botID)
        ChatModel.shared.withdrawExternalAdmissions(forDeletedBot: botID)
        if let next = composition.rosterModel.selectedBotID {
            do { try await select(next) }
            catch { self.error = "切换到剩余 Bot 失败：\(error.localizedDescription)" }
        }
    }

    func createBot(name: String, description: String, color: BotFishColor?,
                   hairstyle: BotFishHairstyle?) async throws -> BotProfile {
        guard let composition else { throw BotRuntimeError.unavailable }
        DebugTelemetry.action("bot", "create", fields: [
            "name_length": name.count,
            "has_description": !description.isEmpty,
            "has_color": color != nil,
            "has_hairstyle": hairstyle != nil,
        ])
        do {
            let profile = try await composition.createBot(
                name: name, description: description, color: color, hairstyle: hairstyle)
            DebugTelemetry.result("bot", "create", ok: true, fields: ["bot_id": profile.id])
            return profile
        } catch {
            DebugTelemetry.result("bot", "create", ok: false, error: error.localizedDescription)
            throw error
        }
    }

    /// Loads (and installs on demand) one Bot's info model for the management
    /// menu's 外观 destination without changing the selected conversation.
    func infoModel(for botID: String) async throws -> BotInfoModel {
        if let info = infoModels[botID] { return info }
        guard let composition else { throw BotRuntimeError.unavailable }
        guard roster?.bots.contains(where: { $0.id == botID }) == true else {
            throw BotTeamHostError.botNotFound(botID)
        }
        try await installModels(botID: botID, composition: composition)
        guard let info = infoModels[botID] else { throw BotRuntimeError.unavailable }
        return info
    }

    private func installModels(botID: String,
                               composition: BotRuntimeComposition) async throws {
        try await hydrateLocalModel(botID: botID, composition: composition)
    }

    /// Reads one Bot's durable rows into its page model now. Coalesces
    /// concurrent callers (a sidebar tap plus a shell-model send) onto one
    /// in-flight hydration instead of building two row services.
    private func hydrateLocalModel(botID: String,
                                   composition: BotRuntimeComposition) async throws {
        if let inFlight = localHydrationTasks[botID] {
            try await inFlight.value
            return
        }
        let task = Task<Void, Error> { @MainActor [weak self] in
            guard let self else { throw CancellationError() }
            try await self.performLocalModelHydration(botID: botID, composition: composition)
        }
        localHydrationTasks[botID] = task
        defer {
            if localHydrationTasks[botID] == task {
                localHydrationTasks.removeValue(forKey: botID)
            }
        }
        try await task.value
    }

    /// Phase A hydration: the local unit (SQLite/JSONL rows + durable outbox)
    /// only. It never waits for a Worker RPC or `unit.start`, so the shell page
    /// renders immediately and the first message queues durably.
    private func performLocalModelHydration(botID: String,
                                            composition: BotRuntimeComposition) async throws {
        let roster = composition.rosterModel
        let profile = roster.profile(for: botID)
        let center = profileCenters[botID] ?? BotProfileCenter(
            botID: botID, store: composition.profileStore,
            legacyName: nil,
            fallbackName: profile?.name ?? BotProfile.defaultMainName,
            appearance: roster.appearance(for: botID) ?? .classic)
        await center.loadProfile()
        let unit = try await composition.ensureLocalUnit(for: botID)
        try await unit.rows.start()
        let driver = await unit.rows.chatDriver()
        let initialBatch = try? await driver.watch(0)
        let initialPresentation = try? await driver.presentation()
        let remote = unit.remote
        // Bind one importer that resolves transport + session atomically from
        // the unit runtime on every send. A restart must not reuse an old
        // transport with a newly created main session.
        let importer = BotWorkspaceAttachmentImporter(
            context: { try await remote.attachmentImportContext() })
        let watchHealthProvider: @Sendable () async -> BotFeedHealth = {
            BotFeedHealth(await unit.rows.watchHealth())
        }
        let onInteraction: () -> Void = { [weak composition] in
            composition?.noteInteraction(for: botID)
        }
        let providerPrompt: () -> BotModelProviderPrompt? = {
            ModelProviderReadiness.liveSendPrompt(signedIn: TonoAccountSession.shared.hasSession)
        }
        let model: BotChatModel
        if let existing = chatModels[botID] {
            // The shell model is already on screen (`.id(botID)` unchanged):
            // attach the real driver in place so nothing flashes or rebuilds.
            existing.attach(profileCenter: center)
            existing.attachProductionDriver(
                driver,
                watchHealthProvider: watchHealthProvider,
                attachmentImporter: importer,
                onInteraction: onInteraction,
                modelProviderPromptProvider: providerPrompt,
                initialBatch: initialBatch,
                initialPresentation: initialPresentation)
            model = existing
        } else {
            let created = BotChatModel(
                context: BotRuntimeContext(botID: botID, botName: center.displayName),
                driver: driver, profileCenter: center)
            // The watch feed's health lives on the row service, not on the frozen
            // seven-member `BotChatDriver` (ui-state.md §1). The model uses it for
            // the header reconnect line; the page never polls it on its own.
            created.watchHealthProvider = watchHealthProvider
            if let initialBatch { created.apply(initialBatch) }
            await created.refreshPresentation()
            created.attachmentImporter = importer
            created.onInteraction = onInteraction
            created.modelProviderPromptProvider = providerPrompt
            model = created
        }
        let infoDriver = await unit.info.infoDriver()
        let info = BotInfoModel(driver: infoDriver, profileCenter: center)
        if let profile {
            model.setMainBot(profile.id == roster.mainBotID)
            info.setMainBot(profile.id == roster.mainBotID)
        }
        profileCenters[botID] = center
        chatModels[botID] = model
        infoModels[botID] = info
        // This Bot's unit and page model are up: admitted requests waiting for it can go.
        ChatModel.shared.scheduleExternalAdmissionPass()
        roster.setRuntimeState(
            BotRosterRuntimeState(fishState: model.fishState, activity: model.activity,
                                  isRunning: model.runningTurnID != nil,
                                  pendingApprovalCount: model.pendingApprovalCount,
                                  runtimeState: composition.state),
            for: botID)
    }

    /// One immediate durable resync after the composition reports a completed
    /// rebind. A Worker restart can replace the live observer and leaves
    /// `botPageActive` unchanged, so without this the page would stay on the
    /// old subscription and wait for the next page activation (the field bug:
    /// the reply only appeared after backgrounding and returning). The loops
    /// read the driver every iteration, so rebuilding it from the current unit
    /// plus one forced resync re-subscribes instead of staying attached to the
    /// previous one.
    func resyncSelectedBot() async {
        guard let composition, let botID = selectedID,
              let model = chatModels[botID] else { return }
        guard let unit = try? await composition.ensureUnit(for: botID) else {
            model.forceResync(.rebind)
            return
        }
        let driver = await unit.rows.chatDriver()
        model.replaceDriver(driver)
    }

    private func startSelectionWatch() {
        guard selectionWatch == nil, pageActive, roster != nil else { return }
        selectionWatch = Task { [weak self] in
            while !Task.isCancelled {
                guard let self else { return }
                await self.syncSelection()
                guard !Task.isCancelled else { return }
                try? await Task.sleep(nanoseconds: 500_000_000)
            }
        }
    }

    private func stopSelectionWatch() {
        selectionWatch?.cancel()
        selectionWatch = nil
    }

    /// The page's visibility change. Pausing stops the only hub-owned polling
    /// loop; resuming starts it with an immediate read so a selection made
    /// while hidden is applied before the first frame.
    func setPageActive(_ active: Bool) {
        guard pageActive != active else { return }
        pageActive = active
        if active {
            if roster != nil { startSelectionWatch() }
        } else {
            stopSelectionWatch()
        }
    }

    private func syncSelection() async {
        guard let roster else { return }
        if let selected = roster.selectedBotID, selected != selectedID {
            beginSelect(selected, deferHydrationForDrawerClose: false)
        }
    }

    private func dropCaches(_ botID: String) {
        localHydrationTasks.removeValue(forKey: botID)?.cancel()
        chatModels[botID]?.setPageActive(false)
        chatModels.removeValue(forKey: botID)
        infoModels.removeValue(forKey: botID)
        profileCenters.removeValue(forKey: botID)
        if selectedID == botID { selectedID = nil }
    }
}

enum BotRuntimeError: Error, LocalizedError {
    case unavailable
    var errorDescription: String? { "Bot 运行时还没有准备好。" }
}

extension BotFeedHealth {
    /// Bridges the row service's verdict into the model's own value. The two
    /// types exist separately because `BotChatModel.swift` must compile
    /// without the production service (the E2E chat-model bundle), while this
    /// page is the one owner of the production wiring.
    init(_ health: BotProductionWatchHealth) {
        switch health {
        case .healthy: self = .healthy
        case .degraded(let reason, let since): self = .degraded(reason: reason, since: since)
        }
    }
}

struct BotProductionPage: View {
    var openDrawer: () -> Void
    var onOpenSettings: () -> Void
    @State private var chat = ChatModel.shared
    @State private var hub = BotProductionHub.shared
    @Environment(\.botPageActive) private var botPageActive

    init(openDrawer: @escaping () -> Void = {}, onOpenSettings: @escaping () -> Void = {}) {
        self.openDrawer = openDrawer
        self.onOpenSettings = onOpenSettings
    }
    @State private var infoRequest: BotInfoPresentationRequest?
    @State private var showTVMotionController = false
    @State private var tvMotionEndpoint: (host: String, port: UInt16)?
    @State private var showDiscover = false
    @State private var deviceConnectSheet: BotDeviceConnectSheetTarget?
    @State private var deviceCoordinator = DeviceSessionCoordinator.shared
    /// A resume from the background routinely passes through `.recovering`
    /// for a moment; only a recovery that is still running after the grace
    /// period is worth a banner (errors stay immediate).
    @State private var recoveringBannerDue = false
    private static let recoveringBannerGrace: Duration = .seconds(2)

    var body: some View {
        Group {
            if let model = hub.chatModel {
                let bannerSpec = runtimeBannerSpec
                BotChatPage(model: model,
                            isMainBot: hub.selectedIsMainBot, cardActions: deviceConnectCardActions,
                            onOpenInfo: { presentInfo(nil) },
                            onOpenInfoSection: { presentInfo($0) },
                            onSelectBot: { botID in
                                // Instant switch: the shell page is painted
                                // synchronously and hydrates in the background.
                                hub.beginSelect(botID, deferHydrationForDrawerClose: false)
                            },
                            peerAppearance: { hub.appearance(for: $0) },
                            peerIsMainBot: { $0 == hub.mainBotID },
                            peerReaction: { hub.roster?.entry(for: $0)?.reaction },
                            openDrawer: openDrawer,
                            hasOnlineDevices: deviceCoordinator.hasOnlineDevices,
                            onConnectDevice: { showDiscover = true },
                            onOpenSettings: onOpenSettings,
                            handleExternalDeepLink: { hub.handleDeepLink($0) },
                            topBanner: bannerSpec.map { AnyView(banner($0)) },
                            suppressFeedDegradedNotice: bannerSpec != nil)
                .id(model.context.botID)
                .task(id: chat.botRuntimeState == .recovering) {
                    recoveringBannerDue = false
                    guard chat.botRuntimeState == .recovering else { return }
                    try? await Task.sleep(for: Self.recoveringBannerGrace)
                    if !Task.isCancelled, chat.botRuntimeState == .recovering {
                        recoveringBannerDue = true
                    }
                }
                .onAppear { model.setPageActive(botPageActive) }
                .onDisappear {
                    model.setPageActive(false)
                    BotVisibleChat.shared.clear(model.context.botID)
                }
                .task(id: "visible:\(model.context.botID):\(botPageActive)") {
                    BotVisibleChat.shared.set(botPageActive ? model.context.botID : nil)
                }
                .task(id: "watch:\(model.context.botID):\(botPageActive):\(model.driverGeneration)") {
                    guard botPageActive else {
                        model.setPageActive(false)
                        return
                    }
                    model.setPageActive(true)
                    await model.watchLoop()
                }
                .task(id: "live:\(model.context.botID):\(botPageActive):\(model.driverGeneration)") {
                    guard botPageActive else {
                        model.setPageActive(false)
                        return
                    }
                    model.setPageActive(true)
                    await model.liveLoop()
                }
                .sheet(isPresented: $showDiscover) {
                    NavigationStack {
                        ConnectorsPage(initialTab: .devices, onCloseSheet: { showDiscover = false })
                            .homeSheetDone()
                    }
                    .homeSheetChrome()
                }.modifier(BotDeviceConnectSheetModifier(target: $deviceConnectSheet))
            } else if let error = hub.error {
                unavailable(error)
            } else {
                VStack(spacing: 12) {
                    ProgressView()
                    Text("正在连接 Bot…")
                        .botSecondaryFont()
                        .foregroundStyle(HomeSpec.textSecondary)
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .background(HomeSpec.page)
                .task { await hub.connect(chat: chat) }
            }
        }
        .background(HomeSpec.page)
        .sheet(item: $infoRequest) { request in
            if let info = hub.infoModel, let botID = hub.selectedBotID {
                BotInfoPage(model: info, isMainBot: hub.selectedIsMainBot,
                            initialSection: request.section,
                            highlightRoutineID: request.routineID,
                            onDelete: hub.selectedIsMainBot ? nil : { try await hub.deleteBot(botID) },
                            onOpenTVMotionController: DeviceBotRegistry.shared.isAndroidTVBot(botID) ? {
                                tvMotionEndpoint = DeviceBotRegistry.shared.androidTVEndpoint(forBot: botID)
                                infoRequest = nil
                                DispatchQueue.main.asyncAfter(deadline: .now() + 0.3) {
                                    showTVMotionController = true
                                }
                            } : nil)
                    .homeSheetChrome()
            }
        }
        .fullScreenCover(isPresented: $showTVMotionController) {
            TVMotionControllerView(
                initialHost: tvMotionEndpoint?.host,
                initialPort: tvMotionEndpoint.map { Int($0.port) }
            )
        }
        .task {
            if hub.chatModel == nil { await hub.connect(chat: chat) }
            consumePendingInfoRequest()
        }
        .onChange(of: hub.pendingInfo) { _, _ in consumePendingInfoRequest() }
        .onAppear {
            hub.setPageActive(botPageActive)
            hub.chatModel?.setPageActive(botPageActive)
            hub.chatModel?.refreshModelProviderPrompt()
            consumePendingInfoRequest()
        }
        .onDisappear {
            hub.setPageActive(false)
            hub.chatModel?.setPageActive(false)
        }
        .onChange(of: botPageActive) { _, active in
            hub.setPageActive(active)
            hub.chatModel?.setPageActive(active)
            if active { hub.chatModel?.refreshModelProviderPrompt() }
        }
        .onChange(of: chat.modelProviderIssue) { _, _ in
            hub.chatModel?.refreshModelProviderPrompt()
        }
        .task {
            for await _ in await TonoAccountSession.shared.states() {
                hub.chatModel?.refreshModelProviderPrompt()
            }
        }
        // A rebind completes while `botPageActive` stays true. Resync the
        // moment the composition is ready again instead of waiting for a scene
        // flip or the next 800 ms tick; `setPageActive` covers the scene-resume
        // half through the existing `botPageActive` plumbing.
        .onChange(of: chat.botRuntimeState) { old, new in
            guard new == .ready, old != .ready else { return }
            Task { await hub.resyncSelectedBot() }
        }
        .trackDebugPage("bot_production_page")
    }

    private func presentInfo(_ section: BotInfoSection?) {
        infoRequest = BotInfoPresentationRequest(section: section, routineID: nil)
    }

    private func consumePendingInfoRequest() {
        guard let request = hub.pendingInfo else { return }
        hub.pendingInfo = nil
        infoRequest = request
    }

    private func report(_ error: Error) {
        hub.error = error.localizedDescription
    }

    private enum RuntimeBannerAction {
        case restartEngine
        case retryRuntime
    }

    private struct RuntimeBannerSpec {
        let text: String
        let isError: Bool
        let actionTitle: String
        let action: RuntimeBannerAction
    }

    private var runtimeBannerSpec: RuntimeBannerSpec? {
        // Phase A shows the persisted rows before the engine exists. The
        // engine's own startup is silent (§10.2): no "connecting" line while a
        // launch is in flight. Only a real recovery or a terminal issue is
        // surfaced; the user's own waiting operation still reports its failure.
        if chat.engineNeedsReset {
            // The engine failed and needs the user's one explicit reset. This
            // is a terminal state, not the silent boot path: without this line
            // the Bot page looks usable while every send is queued and no
            // restart affordance exists on this page.
            return RuntimeBannerSpec(text: "引擎需要重启后才能继续", isError: true,
                                     actionTitle: "重试", action: .restartEngine)
        } else if chat.engineUserStopped {
            return RuntimeBannerSpec(text: "引擎已停止；消息会排队，点「启动」后自动发出",
                                     isError: false, actionTitle: "启动", action: .retryRuntime)
        } else if let issue = chat.botRuntimeIssue {
            return RuntimeBannerSpec(text: issue, isError: true,
                                     actionTitle: "重试", action: .retryRuntime)
        } else if chat.botRuntimeState == .recovering, recoveringBannerDue {
            return RuntimeBannerSpec(text: "Bot 连接中断，正在重新同步…",
                                     isError: false, actionTitle: "重试", action: .retryRuntime)
        }
        return nil
    }

    private func banner(_ spec: RuntimeBannerSpec) -> some View {
        HStack(spacing: 10) {
            Text(spec.text)
                .botSecondaryFont()
                .foregroundStyle(spec.isError ? NativeParityTokens.error : HomeSpec.textSecondary)
                .frame(maxWidth: .infinity, alignment: .leading)
                .fixedSize(horizontal: false, vertical: true)
            Button(spec.actionTitle) {
                Task {
                    switch spec.action {
                    case .restartEngine:
                        await chat.restartEngine()
                        await hub.resyncSelectedBot()
                    case .retryRuntime:
                        await hub.retry(chat: chat)
                    }
                }
            }
            .botSecondaryFont(weight: .medium)
            .foregroundStyle(HomeSpec.textPrimary)
            .frame(minWidth: 44, minHeight: 44)
        }
        .padding(.leading, 14)
        .padding(.trailing, 8)
        .padding(.vertical, 4)
        .background(HomeSpec.surface, in: RoundedRectangle(cornerRadius: 16, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 16, style: .continuous)
                .strokeBorder(HomeSpec.borderList, lineWidth: 0.5)
        )
        .padding(.horizontal, HomeSpec.contentInset)
        .padding(.top, 8)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("bot.runtime.status")
    }

    private func unavailable(_ message: String) -> some View {
        VStack(spacing: 16) {
            BotFailureRow(message: message)
            Button("重试") {
                Task { await hub.retry(chat: chat) }
            }
            .buttonStyle(BotTextButtonStyle())
            .botHitTarget()
            .accessibilityIdentifier("bot.runtime.retry")
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .padding(HomeSpec.contentInset)
        .background(HomeSpec.page)
    }
}

// MARK: - Bot drawer host

private struct BotAppearanceRequest: Identifiable {
    let id = UUID()
    let botID: String
}

/// Production host for the Bot rail. NativeShell owns the slide/scrim/
/// persistent mechanics, exactly as it does for the session drawer; this view
/// supplies the one shared hub, the management/Add dialogs and the per-Bot
/// profile actions.
struct BotDrawerHost: View {
    @Binding var isOpen: Bool
    var topInset: CGFloat
    var bottomInset: CGFloat = 0
    var isPersistent = false
    var width: CGFloat = 320
    var fullScreen = false
    var trailingSafeInset: CGFloat = 0
    var recessed = false

    @State private var hub = BotProductionHub.shared
    @State private var showingManage = false
    @State private var appearanceRequest: BotAppearanceRequest?

    var body: some View {
        BotDrawerPanel(isOpen: $isOpen, topInset: topInset, bottomInset: bottomInset,
                       isPersistent: isPersistent, width: width, fullScreen: fullScreen,
                       trailingSafeInset: trailingSafeInset, recessed: recessed,
                       roster: hub.roster, error: hub.error, actions: actions)
            .sheet(isPresented: $showingManage) {
                if let roster = hub.roster {
                    BotManageList(roster: roster, actions: actions)
                }
            }
            .sheet(item: $appearanceRequest) { request in
                BotAppearanceSheet(botID: request.botID, hub: hub)
                    .homeSheetChrome()
            }
            .task {
                if hub.roster == nil {
                    await hub.connect(chat: ChatModel.shared)
                }
            }
        .trackDebugPage("bot_drawer_host")
    }

    private var actions: BotDrawerActions {
        var value = BotDrawerActions()
        value.select = { botID in
            // The drawer is a sheet/panel that closes over 0.28s; defer the
            // SQLite hydration until after that animation so the main thread
            // never stalls mid-dismiss.
            hub.beginSelect(botID, deferHydrationForDrawerClose: !isPersistent)
        }
        value.create = { name, color, hairstyle in
            try await hub.createBot(name: name, description: "", color: color, hairstyle: hairstyle)
        }
        value.rename = { botID, name in
            guard let roster = hub.roster else { throw BotRuntimeError.unavailable }
            try await roster.rename(botID, to: name)
        }
        value.setMain = { botID in
            await hub.roster?.setMain(botID)
        }
        value.setHidden = { botID, hidden in
            await hub.roster?.setHidden(botID, hidden: hidden)
        }
        value.delete = { botID in
            try await hub.deleteBot(botID)
        }
        value.manage = { showingManage = true }
        value.appearance = { botID in openAppearance(botID) }
        value.retry = { Task { await hub.retry(chat: ChatModel.shared) } }
        value.close = { if !isPersistent { isOpen = false } }
        return value
    }

    private func openAppearance(_ botID: String) {
        if showingManage {
            showingManage = false
            Task { @MainActor in
                try? await Task.sleep(for: .milliseconds(350))
                appearanceRequest = BotAppearanceRequest(botID: botID)
            }
        } else {
            appearanceRequest = BotAppearanceRequest(botID: botID)
        }
    }
}

private struct BotAppearanceSheet: View {
    let botID: String
    let hub: BotProductionHub
    @Environment(\.dismiss) private var dismiss
    @State private var model: BotInfoModel?
    @State private var loadError: String?

    var body: some View {
        Group {
            if let model {
                BotInfoPage(model: model, isMainBot: hub.mainBotID == botID,
                             onDelete: hub.mainBotID == botID ? nil : { try await hub.deleteBot(botID) })
            } else if let loadError {
                VStack(spacing: 16) {
                    BotFailureRow(message: loadError)
                    Button("关闭") { dismiss() }
                        .buttonStyle(BotTextButtonStyle())
                        .botHitTarget()
                }
                .padding(HomeSpec.contentInset)
            } else {
                VStack(spacing: 12) {
                    ProgressView()
                    Text("正在读取 Bot 信息…")
                        .botSecondaryFont()
                        .foregroundStyle(HomeSpec.textSecondary)
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .background(HomeSpec.page)
            }
        }
        .task {
            guard model == nil, loadError == nil else { return }
            do { model = try await hub.infoModel(for: botID) }
            catch { loadError = error.localizedDescription }
        }
        .trackDebugPage("bot_appearance_sheet")
    }
}

private enum BotDeviceConnectSheetTarget: String, Identifiable {
    case adb
    case bluetooth
    case metalio
    case mcp

    var id: String { rawValue }
}

private struct BotDeviceConnectSheetModifier: ViewModifier {
    @Binding var target: BotDeviceConnectSheetTarget?

    func body(content: Content) -> some View {
        content.sheet(item: $target) { destination in
            NavigationStack {
                switch destination {
                case .adb:
                    AndroidADBSettingsPage()
                case .bluetooth:
                    BluetoothDevicesPage()
                case .metalio:
                    MetalioConnectPage()
                case .mcp:
                    MCPSettingsPage()
                }
            }
            .homeSheetChrome()
        }
    }
}

private extension BotProductionPage {
    var deviceConnectCardActions: BotCardActions {
        var actions = BotCardActions()
        actions.selectBot = { botID in
            // A card's 去对话 is an instant switch: paint the shell page now and
            // hydrate its durable rows in the background.
            hub.beginSelect(botID, deferHydrationForDrawerClose: false)
        }
        actions.openManualADB = {
            deviceConnectSheet = .adb
        }
        actions.openDiscoverDevices = {
            showDiscover = true
        }
        actions.openMetalioConnectQR = {
            deviceConnectSheet = .metalio
        }
        actions.openLANMCPConnect = {
            deviceConnectSheet = .mcp
        }
        return actions
    }
}

extension BotProductionHub {
    /// Client-local `device_connect` rescan (`spec/bot/v1/cards.md` §10):
    /// updates the card durably via `device_connect.refresh` without starting an LLM turn.
    func refreshDeviceConnectCard(row: BotUIRow) async {
        guard let composition else { return }
        let categories = (row.body["scannedCategories"]?.array ?? [])
            .compactMap(\.string)
            .compactMap(BotDeviceDiscoveryCategory.init(rawValue:))
        let query = row.body["query"]?.string
        do {
            try await composition.refreshDeviceConnectCard(
                botID: row.botID,
                cardRowID: row.id,
                cardKey: row.body.cardKey,
                categories: categories,
                query: query
            )
            await pullRows(for: row.botID)
        } catch {
            self.error = "重新扫描失败：\(error.localizedDescription)"
        }
    }
}
