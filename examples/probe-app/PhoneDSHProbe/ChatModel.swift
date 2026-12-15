// SPDX-License-Identifier: MIT
import PhoneDSHSSH
// phone-dsh phone DSH — iOS probe app: interactive chat over the phone host.
//
// The Chat page boots the same `PhoneDSHHost` the scenario runner uses, opens
// one harness session on `/dsh/workspace` and lets a person type prompts and
// watch the agent work: streamed assistant text, every tool call with its
// arguments, every tool result, turn endings and usage. The model credential
// stays on the host side (Keychain → `CredentialProvider`); the Worker only
// ever sees a placeholder key, exactly like the scenario runner.

import Foundation
import Observation
import ProbeKit
import SwiftUI
import UIKit
import CryptoKit
import PhoneDSHAgentCore
import PhoneDSH
import enum PhoneDSHController.DeviceTier
import struct PhoneDSHController.BudgetTable
import struct PhoneDSHController.RestartPolicy
import PhoneDSHEngine
import PhoneDSHShell
import PhoneDSHADB
import PhoneDSHBot
import PhoneDSHBLE
import PhoneDSHVenus

// MARK: - Settings persistence

/// Non-model preferences still live in UserDefaults. The model service,
/// endpoint and API key live only in `PhoneModelProviderSettings` (one
/// non-secret document plus the device Keychain); both the native Chat page and
/// the complete Web page read that same authority at every host start. There is
/// no second base-URL/key fallback to keep an old service alive after deletion.
enum ChatSettings {
    private static let egressKey = "chat.egress.allow"
    private static let egressStashKey = "phoneDSH.egressListBeforeAllowAll"
    private static let egressLegacyMigratedKey = "chat.egress.migratedLegacyDefaultV1"
    /// Legacy 14-host default allow list kept for toggle-off recovery.
    static let defaultEgressAllow = "wttr.in, api.open-meteo.com, geocoding-api.open-meteo.com, api.github.com, raw.githubusercontent.com, github.com, pypi.org, files.pythonhosted.org, registry.npmjs.org, cdn.jsdelivr.net, unpkg.com, en.wikipedia.org, zh.wikipedia.org, example.com"
    /// A single `*` admits every host; the gateway and the credential provider both understand it.
    static let allowAllEgress = "*"
    /// Fresh installs default to `*` (`PC-20261204`). Pure getter with no write side effects.
    static var egressAllow: String {
        get {
            UserDefaults.standard.string(forKey: egressKey)
                ?? ProcessInfo.processInfo.environment["PDSH_EGRESS_ALLOW"]
                ?? allowAllEgress
        }
        set {
            UserDefaults.standard.set(newValue, forKey: egressKey)
            UserDefaults.standard.set(true, forKey: egressLegacyMigratedKey)
        }
    }

    /// One-time migration for existing installs that still hold the unmodified
    /// legacy 14-host default list (`PC-20261204`): upgrades them to `*` while
    /// stashing the legacy list for toggle-off recovery. Customized lists stay
    /// untouched, and any subsequent toggle-off/restore is never overwritten.
    @discardableResult
    static func migrateLegacyDefaultEgressIfNeeded(defaults: UserDefaults = .standard) -> Bool {
        if defaults.bool(forKey: egressLegacyMigratedKey) {
            return false
        }
        defaults.set(true, forKey: egressLegacyMigratedKey)
        guard let stored = defaults.string(forKey: egressKey) else {
            return false
        }
        if parseHostSet(stored) == parseHostSet(defaultEgressAllow) {
            if defaults.string(forKey: egressStashKey) == nil {
                defaults.set(stored, forKey: egressStashKey)
            }
            defaults.set(allowAllEgress, forKey: egressKey)
            return true
        }
        return false
    }

    private static func parseHostSet(_ list: String) -> Set<String> {
        Set(list.split(separator: ",")
            .map { $0.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() }
            .filter { !$0.isEmpty })
    }

    private static let keepAliveKey = "chat.background.keepalive"
    /// Keep the agent running in the background with a silent audio session
    /// (instead of parking the host). On by default.
    static var backgroundKeepAlive: Bool {
        get { SilentAudioKeepAlive.isConfigured && (UserDefaults.standard.object(forKey: keepAliveKey) as? Bool ?? true) }
        set { UserDefaults.standard.set(newValue, forKey: keepAliveKey) }
    }
}

// MARK: - Transcript items

/// One server-registered command exposed by the active DSH session.
struct NativeCommandDescriptor: Identifiable, Equatable {
    let name: String
    let description: String
    let inputHint: String?
    let acceptsAttachments: Bool
    /// DSH `definitionId`. The official composer menu keys its localized face
    /// on this identity, never on the display copy.
    var definitionID: String? = nil
    /// Parsed from the catalog's `input` object: official clients only claim
    /// arguments from a command that declares an input shape; a bare pick of
    /// every other row executes the command directly.
    var hasInput: Bool = false
    var id: String { name }
}

/// The immediate canonical Remote acknowledgment for a command invocation.
struct NativeCommandExecution: Identifiable, Equatable {
    let id: String
    let name: String
    let line: String
    let kind: String
    let text: String?
}

/// One row of the composer's localized command face.
struct NativeCommandFace: Equatable {
    let title: String
    let description: String
    /// Localized input spelling written into the draft (official `claimToken`).
    let token: String
    /// SF Symbol standing in for the official icon asset.
    let icon: String
}

/// The composer menu's command vocabulary: the localized face of the
/// first-party DSH commands plus the token/alias resolution the web client
/// performs before it executes a typed line.
///
/// The Host catalog carries English descriptors (`compact`, `Compact older
/// conversation history`). Official clients replace the six built-ins with the
/// `command` locale namespace (`packages/client/ui-commands/src/client/`:
/// `presentation.ts`, `locales.ts`, `resolution.ts`) and keep the catalog text
/// for every other row. The phone has no locale seat for that namespace, so the
/// same table is carried here, keyed by `definitionId` first and by canonical
/// name for hosts that omit it.
enum NativeCommandCatalog {
    private static let facesByDefinition: [String: NativeCommandFace] = [
        "@deepseek-ai/dsh-command-goal":
            NativeCommandFace(title: "目标", description: "设置或查看长期任务目标",
                              token: "目标", icon: "target"),
        "@deepseek-ai/dsh-plan-mode":
            NativeCommandFace(title: "计划", description: "进入或退出计划模式",
                              token: "计划", icon: "list.bullet.rectangle"),
        "@deepseek-ai/dsh-command-feedback":
            NativeCommandFace(title: "反馈", description: "发送关于当前会话的反馈",
                              token: "反馈", icon: "paperplane"),
        "@deepseek-ai/dsh-command-compact":
            NativeCommandFace(title: "压缩", description: "压缩以上对话内容",
                              token: "压缩", icon: "rectangle.compress.vertical"),
        "@deepseek-ai/dsh-permission-presets":
            NativeCommandFace(title: "权限", description: "切换权限预设（沙箱模式与审批策略）",
                              token: "权限", icon: "lock.shield"),
        "@deepseek-ai/dsh-session-log-export":
            NativeCommandFace(title: "下载日志", description: "将当前会话内容导出为 ZIP",
                              token: "导出", icon: "square.and.arrow.down"),
    ]

    /// Canonical catalog name → definition id, used when the phone Host's
    /// descriptor carries no `definitionId`.
    private static let definitionByCommandName: [String: String] = [
        "goal": "@deepseek-ai/dsh-command-goal",
        "plan": "@deepseek-ai/dsh-plan-mode",
        "feedback": "@deepseek-ai/dsh-command-feedback",
        "compact": "@deepseek-ai/dsh-command-compact",
        "permission": "@deepseek-ai/dsh-permission-presets",
        "export": "@deepseek-ai/dsh-session-log-export",
    ]

    /// Typed spellings official `TOKEN_ALIASES` resolves, plus the canonical
    /// English names. Keys are lowercased; Chinese tokens are unaffected.
    private static let commandNameByToken: [String: String] = [
        "goal": "goal", "目标": "goal",
        "plan": "plan", "计划": "plan",
        "feedback": "feedback", "反馈": "feedback",
        "compact": "compact", "压缩": "compact",
        "permission": "permission", "权限": "permission",
        "export": "export", "导出": "export",
    ]

    static func definitionID(for descriptor: NativeCommandDescriptor) -> String? {
        if let id = descriptor.definitionID, !id.isEmpty { return id }
        return definitionByCommandName[descriptor.name.lowercased()]
    }

    /// The localized menu face for a first-party descriptor; nil for any other
    /// row, which keeps its catalog name and description.
    static func face(for descriptor: NativeCommandDescriptor) -> NativeCommandFace? {
        definitionID(for: descriptor).flatMap { facesByDefinition[$0] }
    }

    static func title(for descriptor: NativeCommandDescriptor) -> String {
        face(for: descriptor)?.title ?? descriptor.name
    }

    static func description(for descriptor: NativeCommandDescriptor) -> String {
        face(for: descriptor)?.description ?? descriptor.description
    }

    static func icon(for descriptor: NativeCommandDescriptor) -> String {
        face(for: descriptor)?.icon ?? "terminal"
    }

    /// Resolve a typed token (with or without the leading slash) against the
    /// live catalog, the way official `resolveCommand` does: the registered
    /// name first, then the localized spelling of a known definition. Case is
    /// folded so a phone keyboard's autocapitalized `Compact` still resolves.
    static func resolve(_ typed: String, in commands: [NativeCommandDescriptor]) -> NativeCommandDescriptor? {
        let token = typed.hasPrefix("/") ? String(typed.dropFirst()) : typed
        let trimmed = token.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return nil }
        if let exact = commands.first(where: { $0.name == trimmed }) { return exact }
        if let folded = commands.first(where: { $0.name.lowercased() == trimmed.lowercased() }) { return folded }
        guard let canonical = commandNameByToken[trimmed.lowercased()] else { return nil }
        return commands.first { descriptor in
            descriptor.name.lowercased() == canonical
                || definitionID(for: descriptor) == definitionByCommandName[canonical]
        }
    }

    /// Official `/command 不接受附件` refusal, surfaced before a line is sent.
    static func attachmentRefusal(for name: String) -> String {
        "/\(name) 不接受附件，请先移除附件"
    }
}

/// Compaction wording and marker assembly shared by the live stream and the
/// durable projection, so one compaction always reads as one row.
///
/// Official strings come from `packages/client/ui-chat/src/client/locale.ts`
/// (`message.compaction*`) and the marker shape from
/// `chat/CompactionItem.tsx`: title 上下文已压缩, one collapsed summary line,
/// the summary itself behind a disclosure (not modelled by the phone row yet).
enum NativeCompaction {
    static let title = "上下文已压缩"
    static let running = "正在压缩…"
    static let expand = "点击查看压缩摘要"
    static let unavailable = "压缩摘要不可用"
    /// Official `message.compaction.commandTitle` for a manual `/compact`.
    static let manualTitle = "compact"

    static func completed(items: Int, tokens: Int) -> String {
        "已压缩 \(items) 条历史记录（约 \(tokens) tokens）"
    }

    /// Durable facts cited by one replacement checkpoint.
    struct Facts: Equatable {
        var itemCount: Int?
        var tokenCount: Int?
        var summary: String?
        /// Settlement text of the manual command that produced the checkpoint.
        var commandText: String?
    }

    /// The row's single summary line, in official precedence: structured
    /// counts, then the manual command settlement, then the disclosure hint
    /// and finally the unavailable note.
    static func summaryLine(for facts: Facts) -> String {
        if let items = facts.itemCount, let tokens = facts.tokenCount {
            return completed(items: items, tokens: tokens)
        }
        if let text = facts.commandText, !text.isEmpty { return text }
        if let summary = facts.summary, !summary.isEmpty { return expand }
        return unavailable
    }

    static func summaryLine(forSummary summary: String) -> String {
        summary.isEmpty ? unavailable : summary
    }
}

/// One durable DSH session journal record shown in the native trajectory ledger.
/// `payload` preserves the original event envelope for detail inspection.
struct NativeTrajectoryEntry: Identifiable, Equatable {
    enum Category: String, CaseIterable, Identifiable {
        case systemPrompt, userMessage, steeringMessage, developerMessage, assistantMessage, toolCall, toolResult
        case requestBoundary, compaction, command, sessionBoundary, otherBusiness
        var id: String { rawValue }
    }

    let id: String
    let sessionID: String
    let seq: Int
    let timestamp: Date
    let eventType: String
    let category: Category
    let preview: String
    let payload: JSONValue
}

/// A permission the harness asked for and the person has not answered yet.
struct ChatPermission: Identifiable, Equatable {
    let id: String
    let tool: String
    let summary: String
    /// 这次工具调用的参数,只用来在卡上写相对路径/命令原文;拿不到就是空。
    var arguments: [String: String] = [:]

    /// nil means this request must stay one-shot (destructive/unknown).
    var alwaysGrantKey: String? {
        DSHApprovalPolicy.grantKey(tool: tool, arguments: arguments)
    }
}

/// One current-session permission mode returned by the active DSH Worker.
struct NativeAccessMode: Identifiable, Equatable, Sendable {
    let id: String
    let name: String
    let description: String?
}

/// UI wording for permission modes, keyed only by the stable catalog id.
/// The host's `name` is deliberately ignored: it can be an internal English
/// code (`danger-full-access`, `workspace-write`) that must never reach the UI.
/// An id without a mapping is not shown at all.
enum AccessModeWording {
    static func title(for id: String) -> String? {
        switch id {
        // 名字只翻成中文,不合并档位、不改宿主的顺序;翻不出中文的一律不露代号。
        case "read-only", "phone-read-only": return "仅可查看"
        case "workspace-write", "phone": return "工作区内修改"
        case "danger-full-access", "bypassPermissions": return "完全权限"
        case "auto": return "自动判断"
        case "plan": return "只出方案"
        case "acceptEdits": return "改前不问"
        default: return nil
        }
    }

    /// 只能拿来报状态、不能给人选的两档:当前组合没匹配上任何预设时的那一格。
    static func statusText(forCurrent id: String?) -> String? {
        guard let id else { return nil }
        if id == "custom" { return "自定义 · 当前" }
        return title(for: id) == nil ? "其它模式 · 当前" : nil
    }

    /// 没有命名映射的模式(落到「其它模式」),菜单里选它之前先说明一句。
    static func isUnnamed(_ id: String) -> Bool { title(for: id) == "其它模式" }

    /// Extra sentence for the modes that widen what the agent may do without
    /// asking. Keyed by the same ids so both ids that mean 全部放开 share one
    /// sentence.
    static func confirmationMessage(for id: String) -> String? {
        switch id {
        case "bypassPermissions", "danger-full-access":
            return "之后改文件、跑命令都不再问你。"
        case "acceptEdits":
            return "开了之后，改文件不再问，跑命令还会问。"
        default:
            // 未命名的模式:选它之前把「这是它自己决定的」说清楚。
            return title(for: id) == "其它模式"
                ? "这个模式没在这个版本里命名,行为由它自己决定。"
                : nil
        }
    }
}

// MARK: - Model

/// PC runtime handed to a non-phone `ChatModel`: the PCLink client, its DSH
/// Remote backpack and a live connection projection. The phone instance never
/// has one.
struct PCWorkspaceRuntime {
    let backendID: BackendID
    let backend: PCWorkspaceBackend
    let client: any PCLinkClientProtocol
    let connection: @MainActor () -> PCWorkspaceConnection
}

/// Owns the host, the harness session and the transcript. One instance per app
/// launch per backend; the page observes the instance the drawer selected.
@MainActor
@Observable
final class ChatModel {
    /// The phone backend's instance (`BackendID.phone`). D2 adds
    /// `ChatModel(pcRuntime:)` instances registered by `WorkspaceModels`; this
    /// singleton stays the phone one.
    static let shared = ChatModel()

    /// Non-nil for the PC backend (PCLink D2). The phone path keeps the host.
    @ObservationIgnored private var pcRuntime: PCWorkspaceRuntime?

    init() {
        if ChatSettings.migrateLegacyDefaultEgressIfNeeded() {
            egressAllow = ChatSettings.egressAllow
        }
        startOutboxStartupScanIfNeeded()
    }

    /// PC workspace instance (PCLink D2). It never owns a `PhoneDSHHost` or the
    /// phone Bot runtime; transport/harness resolve through `pcRuntime.backend`.
    init(pcRuntime: PCWorkspaceRuntime) {
        self.pcRuntime = pcRuntime
    }

    deinit {
        // NotificationCenter retains the block observer, so an instance that
        // goes away must remove its token instead of leaving a live block.
        if let protectedDataObserver {
            NotificationCenter.default.removeObserver(protectedDataObserver)
        }
    }

    #if DEBUG
    /// Hosted reconciliation tests own a temporary outbox and script the
    /// authoritative read-back. It skips the app's startup scan, so no real
    /// user queue is touched.
    init(outbox: SendOutbox, readBack: @escaping (SendOutboxEntry) async -> SendOutboxReadBack) {
        self.injectedOutbox = outbox
        self.injectedReadBack = readBack
    }
    #endif

    /// Host-private durable queue directory. It is not a P18 settings key and
    /// never enters `dsh/home/*.json`.
    static var sendOutboxDirectory: URL {
        let base = FileManager.default
            .urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? FileManager.default
                .urls(for: .documentDirectory, in: .userDomainMask)[0]
        return base.appendingPathComponent("phone-dsh", isDirectory: true)
            .appendingPathComponent("send-outbox", isDirectory: true)
    }

    /// A new process resumes `queued` / `outcomeUnknown` / `accepted` entries;
    /// it never invents a new rpcId.
    private func startOutboxStartupScanIfNeeded() {
        guard !outboxScanStarted else { return }
        outboxScanStarted = true
        // Work admitted on a locked phone is delivered when it unlocks, even if the App
        // stays in the background (a connected board keeps the process resident).
        protectedDataObserver = NotificationCenter.default.addObserver(
            forName: UIApplication.protectedDataDidBecomeAvailableNotification,
            object: nil, queue: .main
        ) { [weak self] _ in
            Task { @MainActor [weak self] in
                self?.scheduleRecoveryQueueFlush()
                self?.scheduleExternalAdmissionPass()
                // PLAN §2.2: unlock is one wake cause. Without a lease its
                // decision is `nativeOnly`/`defer` unless the process is
                // resident (connected board audio).
                _ = await EngineLaunchOrchestrator.shared.wake(.unlock, lease: nil)
            }
        }
        Task { @MainActor [weak self] in
            guard let self, self.pcRuntime == nil else { return }
            // Admitted and recovered `dispatching` requests are handed over at launch; the
            // pass only writes to the outbox or an already running Bot unit.
            self.scheduleExternalAdmissionPass()
            // Attachment bytes are user data. Only directories without an
            // entry file are orphans; a directory whose entry still exists is
            // a consistency failure handled at dispatch, never GC'd here.
            _ = await self.sendOutbox.collectOrphanAttachments()
            await self.refreshQueuedSendCount()
            if self.outboxNeedsDrain { self.scheduleRecoveryQueueFlush() }
        }
    }

    /// 参数只取一层标量,拼成 [键:字符串];嵌套结构换成 JSON 文本,够卡上用。
    static func flattenedArguments(_ value: JSONValue) -> [String: String] {
        guard let object = value.objectValue else { return [:] }
        var result: [String: String] = [:]
        for (key, item) in object {
            if let string = item.stringValue { result[key] = string }
            else if let number = item.numberValue { result[key] = String(describing: number) }
            else if let data = try? item.encoded(), let text = String(data: data, encoding: .utf8) {
                result[key] = text
            }
        }
        return result
    }
    private static let retryableRequestIDsDefaultsKey = "chat.dsh.retryableRequestIDs"

    /// Visible one-point anchor the Chat page embeds; WebKit needs the page in
    /// a window for the Worker to run (G2-FIX-21).
    let anchor = VisibleEngineAnchor()

    /// Display label for the model the selected provider asked the DSH
    /// session to use. The provider document itself is the source of truth;
    /// this value is refreshed from it whenever the host starts.
    var modelName = ""
    var egressAllow = ChatSettings.egressAllow
    var backgroundKeepAlive = ChatSettings.backgroundKeepAlive

    private(set) var hostState = "stopped"
    private var lastPrompt: (String, [HarnessAttachment])?
    private(set) var statusLine = "Host not started"
    /// The session's DSH goal (the input-dock GoalBar source).
    private(set) var goal: HarnessGoal?
    private(set) var busy = false
    /// Local engine starts that actually began (past the busy/started guard), including restarts.
    /// The chat page shows its "引擎还没启动" card only after one ended without an engine, not
    /// while the launch start is still on its way.
    private(set) var engineStartAttempts = 0
    private(set) var turnRunning = false
    /// Any Bot page turn (selected or a team/routine delivery) participates in
    /// the same background keep-alive decision as the DSH turn.
    private(set) var botTurnsRunning = false
    /// Bumped on every turn boundary. The composer queue re-reads the durable
    /// inbox from this even when `turnRunning` flips false→true between two
    /// observations and no intermediate render is guaranteed.
    private(set) var turnBoundaryRevision = 0
    /// Bumped for every mapped `agent/inbox/spliced` event. Claims/removals do
    /// not map to an event kind, so turn boundaries cover those separately.
    private(set) var inboxSplicedRevision = 0
    private(set) var eventStreamRecovering = false
    private(set) var userFacingError: String?
    /// Non-secret, user-facing explanation of the last search launch decision.
    /// A normal first launch without a model service leaves this nil.
    private(set) var searchLaunchWarning: String?
    /// Exact MCP admission/credential policy for this host. The native MCP
    /// editor and the Web bridge update the same object in place.
    private(set) var mcpAccessPolicy = MCPEgressPolicy()
    /// A long-lived session must not keep unbounded presentation rows in RAM.
    /// Older rows are dropped from the front (the tail is what is on screen);
    /// `transcriptHasMore` keeps the paging affordance so they can be loaded
    /// again through `loadEarlierTranscript`.
    static let maximumTranscriptItems = 600
    private(set) var items: [ChatItem] = [] {
        didSet {
            itemsRevision &+= 1
            if !applyingStreamChunks { transcriptStructureRevision &+= 1 }
        }
    }
    /// Monotonic transcript revision. The timeline cache keys on this instead
    /// of re-filtering/grouping `items` in every view body.
    private(set) var itemsRevision = 0
    /// Only the stream drain may promise that all preceding rows are intact.
    /// Every other mutation invalidates the timeline's incremental fast path.
    private(set) var transcriptStructureRevision = 0
    @ObservationIgnored private var applyingStreamChunks = false
    private(set) var transcriptHasMore = false
    private(set) var transcriptError: String?
    private(set) var trajectoryEntries: [NativeTrajectoryEntry] = []
    private(set) var trajectoryHasMore = false
    private(set) var trajectoryError: String?
    private(set) var availableCommands: [NativeCommandDescriptor] = []
    private(set) var commandsLoading = false
    private(set) var commandsError: String?
    private(set) var pendingPermission: ChatPermission?
    /// 工具名到最近一次参数:权限请求本身不带参数,靠这层对上这次调用。
    private var recentToolArguments: [String: [String: String]] = [:]
    private(set) var pendingQuestion: HarnessQuestion?
    private(set) var availableAccessModes: [NativeAccessMode] = []
    private(set) var currentAccessMode: String?
    private(set) var accessModeError: String?
    /// True while this session's permission catalog/projection is being read,
    /// including the automatic retries; the composer shows a small spinner
    /// instead of a page banner.
    private(set) var accessModeLoading = false
    /// Bumped by every refresh so an older retry loop stops as soon as a newer
    /// refresh (or a session switch) starts.
    private var accessModeRefreshGeneration = 0
    private(set) var inputTokens = 0
    private(set) var outputTokens = 0
    private(set) var modelRequests = 0
    private(set) var sessionStats: NativeSessionStats?
    private(set) var tokenUsage: NativeTokenUsage?
    private(set) var contextPressure: NativeContextPressure?
    private(set) var contextBreakdown: NativeContextBreakdown?
    /// Raw `session/projections` values from the last refresh. The session
    /// page consumes `todos/plan/inbox/userQuestions/subagentCatalog/goal/title`
    /// from this one snapshot instead of making a separate call per surface.
    private(set) var projectionValues: JSONValue?
    var projectedTodos: JSONValue? { projectionValues?["todos"] }
    var projectedPlan: JSONValue? { projectionValues?["plan"] }
    var projectedInbox: JSONValue? { projectionValues?["inbox"] }
    var projectedQuestions: JSONValue? { projectionValues?["userQuestions"] }
    var projectedSubagents: JSONValue? { projectionValues?["subagentCatalog"] }
    var projectedGoal: JSONValue? { projectionValues?["goal"] }
    var projectedTitle: String? { projectionValues?["title"]?.stringValue }
    /// Session projection `agentPreset` is a recorded preset identity; the
    /// header shows it as a read-only label (the picker lives in settings).
    var projectedAgentPreset: String? {
        projectionValues?["agentPreset"]?.stringValue
            .flatMap { $0.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? nil : $0 }
    }

    /// `agentPresets/list` display names keyed by preset id; the header falls
    /// back to the recorded id until the roster arrives.
    private(set) var agentPresetNames: [String: String] = [:]
    var agentPresetLabel: String? {
        guard let id = projectedAgentPreset else { return nil }
        return agentPresetNames[id] ?? id
    }

    func refreshAgentPresetNames() async {
        guard agentPresetNames.isEmpty else { return }
        do {
            let transport = try await transportForManagement()
            let response = try await transport.call("agentPresets/list", args: .object([:]))
            var names: [String: String] = [:]
            for row in response["presets"]?.arrayValue ?? [] {
                guard let id = row["id"]?.stringValue else { continue }
                names[id] = row["name"]?.stringValue ?? id
            }
            agentPresetNames = names
        } catch {
            // The read-only label keeps the id if the roster is unavailable.
        }
    }

    /// Host-declared image attachment limits; fall back to the deployment
    /// defaults when the projection is absent.
    var imageLimits: NativeImageLimits {
        guard let limits = projectionValues?["imageLimits"] else { return .fallback }
        return NativeImageLimits(
            maxImagesPerMessage: limits["maxImagesPerMessage"]?.intValue ?? 20,
            maxImageBytes: limits["maxImageBytes"]?.intValue ?? 20 * 1024 * 1024,
            maxMessageImageBytes: limits["maxMessageImageBytes"]?.intValue ?? 200 * 1024 * 1024)
    }

    /// Closed-Turn control state. `nil` for the open Turn (official renders no
    /// control row while running).
    func turnProcessState(for turn: Int) -> NativeTurnProcessState? {
        NativeTurnStateResolver.resolve(turn: turn, endReasons: turnEndReasons,
                                        startTimes: turnStartTimes, endTimes: turnEndTimes)
    }

    /// Official `todos` projection → the dock's view model. Unknown statuses are
    /// dropped rather than guessed; an empty projection renders no dock.
    var todoDockItems: [NativeTodoItem] {
        (projectedTodos?.arrayValue ?? []).compactMap { row in
            guard let content = row["content"]?.stringValue,
                  let status = NativeTodoItem.Status(wireValue: row["status"]?.stringValue ?? "")
            else { return nil }
            return NativeTodoItem(content: content, status: status)
        }
    }

    /// Official `plan` projection → the composer chip. Absent/null means the
    /// capability or the session state is absent.
    var planModeState: NativePlanModeState? {
        guard let plan = projectedPlan, plan.objectValue != nil else { return nil }
        return NativePlanModeState(active: plan["active"]?.boolValue ?? false,
                                   pending: plan["pending"]?.boolValue ?? false)
    }

    /// `/plan off` through the live command registry, then refresh the folded
    /// projection so the chip disappears only when the host confirms it.
    func exitPlanMode() async {
        _ = await executeCommand(name: "plan", input: "off")
        await refreshNativeMetrics()
    }
    private var nativeMetricsRefreshTask: Task<Void, Never>?
    private var activeTurn: Int?
    private var activeStep: Int?
    /// `turn/start` time for the open Turn, driving the transcript running
    /// clock (distinct from the host `startedAt`).
    private(set) var activeTurnStartedAt: Date?
    /// Durable per-Turn facts for the closed-Turn control row. History replay
    /// needs its own projector facts; live turns fill these from the events.
    private(set) var turnStartTimes: [Int: Date] = [:]
    private(set) var turnEndReasons: [Int: String] = [:]
    private(set) var turnEndTimes: [Int: Date] = [:]
    /// 这次引擎起来的时间点,「运行状态」第一行要报「已运行多久」;停掉就清空。
    private(set) var startedAt: Date?
    /// Rebuilt exactly once per `files` change. Rendering consumes this index
    /// instead of scanning the array in every inline code span.
    private(set) var fileIndex = WorkspaceFileIndex.empty
    private(set) var files: [WorkspaceFile] = [] {
        didSet { fileIndex = WorkspaceFileIndex(files: files) }
    }
    private(set) var previewPath: String?
    private(set) var previewText: String?
    /// App-layer resource meter (S1 round 8): read-only sampling, the
    /// three-band display and its UI degradation. It never changes host
    /// admission or the budgets.md policy actions.
    let resourceMeter = ResourceMeter()
    /// Pending streamed deltas, drained at `ResourceLevel`'s refresh cap.
    private var streamAccumulator = NativeStreamAccumulator()
    /// Current streaming rows' text for the crash-recovery draft. It holds at
    /// most one assistant and one reasoning row; captures copy this small value
    /// instead of scanning `items`.
    private var streamDraftTracker = NativeStreamDraftTracker()
    private var streamFlushTask: Task<Void, Never>?
    /// Serializes off-main workspace scans. `refreshFiles()` only requests a
    /// scan; the traversal never runs on the main actor.
    @ObservationIgnored private lazy var fileRefresh = WorkspaceFileRefreshController(
        scanner: { root in
            await Task.detached(priority: .utility) {
                WorkspaceFileScanner.scan(root: root)
            }.value
        },
        deliver: { [weak self] root, files in
            self?.applyWorkspaceFileSnapshot(root: root, files: files)
        })
    /// Consecutive automatic D24 backoff retries already scheduled. Reset by a
    /// manual/other start path and by a successful adoption.
    private var backoffRetryAttempts = 0
    private var backoffRetryTask: Task<Void, Never>?

    var isStarted: Bool {
        if let pcRuntime { return pcRuntime.connection().isOnline }
        return host != nil
    }

    /// `BackendID` this model serves. The phone singleton is always `.phone`.
    var backendID: BackendID { pcRuntime?.backendID ?? .phone }

    var capabilities: BackendCapabilities { workspaceBackend.capabilities }

    /// Live PC connection for the offline banner and send-disable path.
    var pcConnection: PCWorkspaceConnection? { pcRuntime?.connection() }
    /// A cached tail is on screen for a session the model has not opened yet.
    /// Sending is refused while it is set (review of PR #98, problem P0): the
    /// rows belong to the previewed session, `sessionID` still names the old
    /// one, so a prompt would land in the wrong conversation.
    private(set) var cachedPreview = CachedPreviewCoordinator()
    /// Which queued-send targets the current drain could not activate, and
    /// which the engine reported as gone (host/v1 §10 per-session FIFO).
    private var outboxHolds = OutboxActivationHolds()
    /// True between the background park and the foreground resume (D14).
    private(set) var parked = false {
        didSet { if parked != oldValue { syncContinuedTurn() } }
    }
    /// True while the app is in the background and the silent audio session
    /// keeps the host (and, if WebKit cooperates, the Worker) running.
    private(set) var keepingAlive = false

    private var host: PhoneDSHHost? {
        didSet { if (host == nil) != (oldValue == nil) { syncContinuedTurn() } }
    }
    private var botLaunch: BotRuntimeComposition.Launch?
    /// The one Bot runtime preparation in flight (see `prepareBotRuntime`).
    private var botPrepareTask: Task<Bool, Never>?
    /// Heals the App-owned Bot MCP listener before foreground/resume/cold boot.
    private var botListenerSupervisor: BotMCPListenerSupervisor?
    /// UI-visible Bot runtime state; set by the composition whenever the Host
    /// rebinds, a recovery fails, or the runtime stops.
    private(set) var botRuntimeState: BotRuntimeState = .idle
    var botRuntimeIssue: String? {
        if case .failed(let message) = botRuntimeState { return message }
        return nil
    }
    /// The production Bot page builds its drivers from this composition; it
    /// is created before the first Host so the page never falls back to a
    /// fixture.
    ///
    /// PHONE-ONLY: Bot runtime stays bound to the phone backend (plan v2 §6.2);
    /// a PC workspace never starts or reads it.
    var botRuntime: BotRuntimeComposition? { botLaunch?.composition }
    private var phoneCapabilityBridge: PhoneCapabilityBridge?
    private let keepAlive = SilentAudioKeepAlive.shared
    private var backgroundHeartbeat: Task<Void, Never>?
    /// Harness events handled so far; the background heartbeat logs the delta
    /// so the status log shows whether the Worker made progress while hidden.
    private var eventsHandled = 0
    /// iOS 26 continued-processing window held while a turn runs
    /// (`ContinuedTurnWindow`; typed `AnyObject` for the iOS 17 deployment
    /// target). Submitted only from the foreground.
    private var continuedTurnBox: AnyObject?
    /// `eventsHandled` at the previous window tick (its progress signal).
    private var continuedTurnEventMark = 0
    /// The window was refused or expired during this stretch of turns; no new
    /// submission until every turn has ended, so one refusal is not retried
    /// on every state change.
    private var continuedTurnSuppressed = false
    /// Keeps the process alive while the host drains and parks after the
    /// app left the foreground (the drain window is up to `drainDeadline`).
    private var backgroundTask: UIBackgroundTaskIdentifier = .invalid
    private var harness: (any AgentHarness)?
    private var sessionID: String?
    /// The session the page is showing. While a cached preview or a read-only
    /// materialized projection is painted this is the viewed session, not the
    /// last one the engine opened (W1-B: viewing is not activation).
    var currentSessionID: String? {
        viewedSessionID ?? cachedPreview.previewSessionID ?? sessionID
    }
    /// The row the last drawer tap selected, painted immediately while the
    /// engine/Worker open runs in the background. `sessionID` and `items` stay
    /// on the old session until the new history is durable, so a failed or
    /// superseded open has nothing to roll back.
    private(set) var pendingSessionSwitch: HomeDrawerSwitchPolicy.Pending?
    private var sessionSwitchGeneration = 0
    /// True only once the switch worker actually starts. It is deliberately
    /// separate from `pendingSessionSwitch`: the target title/row is painted in
    /// the tap frame, while the delayed loading pill's 300ms timer must not
    /// start until the drawer has closed and the worker runs.
    private(set) var isSessionSwitchWorkStarted = false
    var switchingSessionID: String? { pendingSessionSwitch?.target.id }
    var switchingSessionTitle: String? { pendingSessionSwitch?.target.title }
    var isSwitchingSession: Bool { pendingSessionSwitch != nil }
    /// The row to mark selected: the optimistic target while a switch runs,
    /// the committed session otherwise.
    var displayedSessionID: String? {
        HomeDrawerSwitchPolicy.displayed(
            current: sessionID.map { HomeDrawerSwitchPolicy.Session(id: $0, title: "") },
            pending: pendingSessionSwitch)?.id
    }
    private var transcriptReady = false
    var isTranscriptReady: Bool { transcriptReady }
    /// Which transcript mutations may run while the App is not on screen. A
    /// background relaunch that re-adopts a large session used to run the whole
    /// page pass as background CPU and the scene-update watchdog killed the app
    /// (`0x8BADF00D` in the SwiftUI display-list update).
    @ObservationIgnored private var transcriptGate = ChatTranscriptGate()
    /// A loaded history page waiting for the scene to become active again.
    /// Always a full replacement, so only the newest one is kept.
    @ObservationIgnored private var pendingTranscriptAdoption: PendingTranscriptAdoption?
    /// The last transcript is on screen from disk while the engine boots.
    private(set) var isShowingCachedTranscript = false
    private var transcriptThroughSeq: Int?
    private var transcriptBeforeSeq: Int?
    private var hostLifecycleTransition = false
    /// App-side resume recovery state. `engineRebuildInProgress` is separate
    /// from `hostLifecycleTransition` because the one automatic rebuild runs
    /// after the host already released its resume gate.
    private var engineRebuildInProgress = false
    private var resumeAutoRebuildsUsed = 0
    private var resumeSlowNotice = false
    private var resumeSlowTask: Task<Void, Never>?
    /// The in-flight resume's wall-clock backstop. It is cancelled when the
    /// App leaves the foreground because the host cancels the resume itself;
    /// a frozen timer must not fire later and rebuild a healthy boot.
    private var resumeWatchdogTask: Task<Void, Never>?
    /// Scene phase as last delivered to the App. Used to decide whether a
    /// cancelled resume should immediately re-arm or wait for the next active.
    /// A background relaunch reports no transition, so the launch value comes
    /// from the process state: the transcript gate must be closed before the
    /// first delivery, not after it.
    private var appIsActive = UIApplication.shared.applicationState != .background
    /// Read-only scene state for `ChatPage`'s follow loop. Observation tracks
    /// the stored property, so a phase change re-runs the page.
    var isAppActive: Bool { appIsActive }
    /// True only while the App is on screen. `appIsActive` is the delivered
    /// signal; `applicationState` is the synchronous authority and also covers
    /// a background relaunch, where iOS never reports a phase transition.
    var isAppForeground: Bool {
        appIsActive && UIApplication.shared.applicationState == .active
    }
    /// Whether the engine may boot, resume or deliver now (host contract §10.1): the App is not in
    /// the background (a cold launch is still `.inactive`), or the process is held resident by an
    /// audio keep-alive — this model's own or another owner's, such as a connected TonoLink board.
    /// Every preparation, drain and voice gate reads this one answer.
    var executionEligible: Bool {
        ChatDeliveryPreparation.executionEligible(
            foreground: UIApplication.shared.applicationState != .background,
            keepingAlive: keepingAlive || continuedTurnRunning, residentAudio: SilentAudioKeepAlive.shared.isActive,
            leaseRemainingMs: activeWakeLease?.remainingMs(),
            leaseThresholdMs: engineLeaseThresholdMs)
    }
    /// The lease threshold for the transition the current host state needs
    /// (host §10.2: resume for a parked host, cold boot otherwise).
    private var engineLeaseThresholdMs: Int64 {
        guard host != nil else { return EngineLaunchThresholds.minLeaseForColdBootMs }
        return parked ? EngineLaunchThresholds.minLeaseForResumeMs : 0
    }
    /// The orchestrator owns one wake at a time and keeps its lease on this
    /// model so every eligibility gate inside phases A–D agrees.
    func adoptWakeLease(_ lease: WakeLease?, reason: WakeReason? = nil) {
        activeWakeLease = lease
        activeWakeReason = reason
    }
    /// Queued sends are delivered only while the phone is unlocked: a locked phone still
    /// admits them durably (the outbox write decides), and the unlock notification or the
    /// next foreground return delivers them.
    var queuedDeliveryEligible: Bool {
        executionEligible && UIApplication.shared.isProtectedDataAvailable
    }
    @ObservationIgnored private var protectedDataObserver: NSObjectProtocol?
    private var outboxSettleTask: Task<Void, Never>?
    private var outboxSettleDeadline: Date?
    /// A start refused while ineligible; the next foreground return performs it.
    private var startDeferredUntilEligible = false
    private var recoveryFlushTask: Task<Void, Never>?
    private var queuedPreparationPaused = false
    private var explicitStopRevision = 0
    private var recoveryFlushRequested = false
    /// Durable send queue (P06/W1-C). The file is the source of truth; this
    /// count only drives the lightweight queued hint.
    private(set) var queuedSendCount = 0
    /// Entries the engine proved lost (`targetLost`, any session), oldest
    /// first. Shown on the live page; only an explicit tap resends or discards
    /// one (PC-20261122-outbox-lost-target).
    private(set) var lostSends: [SendOutboxEntry] = []
    private var outboxNeedsDrain = false
    private var isDrainingOutbox = false
    private var isStartingEngine = false
    /// The lease of the wake currently being served (host §10.2). It is the
    /// third eligibility branch for the wake's whole span (phase A–D); the
    /// orchestrator sets and clears it. `nil` outside an orchestrated wake.
    @ObservationIgnored private(set) var activeWakeLease: WakeLease?
    /// The reason of the orchestrator-owned wake (diagnostics only).
    @ObservationIgnored private(set) var activeWakeReason: WakeReason?
    /// Depth of an orchestrator-owned, silent engine start. The launch writes
    /// no `Booting the Worker…` line and raises no user-facing error; the
    /// status log still records what happened. User-triggered starts keep the
    /// existing visible path.
    private var silentLaunchDepth = 0
    /// Bumped whenever a fresh Host is adopted; the ReadySweep merge key.
    private(set) var engineIncarnation = 0
    /// The engine state the launch policy decides from (host §10.2
    /// `hostState`). A host that failed and needs a reset is `.failed`; an
    /// absent host is `.absent`, a parked one `.parked`.
    var engineHostState: EngineHostState {
        guard host != nil else { return failedHost != nil ? .failed : .absent }
        return parked ? .parked : .running
    }
    /// Manual-recovery flag (`engineNeedsReset`) is the launch policy input.
    /// An explicit user stop pauses queued preparation (host §10.1); the
    /// launch policy maps it to `.deferred`.
    var engineUserStopped: Bool { queuedPreparationPaused }
    /// True while the orchestrator owns a silent start.
    var isSilentLaunch: Bool { silentLaunchDepth > 0 }
    /// Tells the launch orchestrator that a fresh host was adopted. It runs a
    /// sweep unless a wake is already in flight (that wake owns this
    /// incarnation's sweep, §10.2.5 / I4).
    private func announceEngineIncarnation() {
        let incarnation = engineIncarnation
        Task { @MainActor in
            await EngineLaunchOrchestrator.shared.engineIncarnationAdopted(incarnation)
        }
    }
    /// Read-only projection currently painted by W1-A. Non-nil means the page
    /// is showing a materialized copy and no send may go to `sessionID` until
    /// the target is activated.
    private var viewedSessionID: String?
    private var isShowingProjectedTranscript = false
    private struct ProjectedRestore {
        var rows: [ChatItem]
        var statusLine: String
        var transcriptReady: Bool
        var showingCachedTranscript: Bool
        var hasMore: Bool
        var beforeSeq: Int?
        var throughSeq: Int?
    }
    /// The transcript-shape half of a history adoption, parked while the App is
    /// hidden. `items` is the one value whose replacement forces the page
    /// through a fresh `LazyVStack` pass, so it must not change in the
    /// background; the durable turn facts still land immediately because other
    /// state machines read them.
    private struct PendingTranscriptAdoption {
        var sessionID: String?
        var items: [ChatItem]
        var hasMore: Bool
        var beforeSeq: Int?
        var throughSeq: Int?
        var hidesCachedTranscript: Bool
    }
    private var projectedRestore: ProjectedRestore?
    #if DEBUG
    @ObservationIgnored private var injectedOutbox: SendOutbox?
    @ObservationIgnored private var injectedReadBack:
        ((SendOutboxEntry) async -> SendOutboxReadBack)?
    @ObservationIgnored
    private lazy var sendOutbox = injectedOutbox ?? SendOutbox(directory: Self.sendOutboxDirectory)
    #else
    @ObservationIgnored
    private lazy var sendOutbox = SendOutbox(directory: Self.sendOutboxDirectory)
    #endif
    /// External admission journal (P06): `admissions/` beside `send-outbox/` in the same
    /// app-private tree. Opening it is a directory read; it needs no engine or Bot runtime.
    @ObservationIgnored
    private lazy var externalAdmissions = ExternalAdmissionJournal(
        directory: sendOutbox.directory.deletingLastPathComponent()
            .appendingPathComponent("admissions", isDirectory: true))
    @ObservationIgnored private var admissionPassTask: Task<Void, Never>?
    @ObservationIgnored private var admissionPassQueued = false
    private var outboxScanStarted = false
    private var hostResumeWatchdogTimeout =
        ChatHostConfiguration.defaultResumeWatchdogTimeout
    /// One automatic session re-open after a recovery left the open session
    /// without its DSH history. At most one task exists; a park, a manual
    /// switch or a session change abandons it through `sessionReloadToken`.
    private var sessionReloadTask: Task<Void, Never>?
    private var sessionReloadToken = 0
    private(set) var isReloadingSession = false
    // Planned-restart policy (see RestartPolicy): one sample per minute,
    // executed only at a tool-call boundary.
    private var restartPolicyTask: Task<Void, Never>?
    private var restartPolicyHighSamples = 0
    private var restartPolicySawTermination = false
    private var restartPolicyBudget: BudgetTable?
    private var failedHost: PhoneDSHHost?
    private(set) var engineNeedsReset = false
    /// One automatic reset per process launch (see ``start(autoRecover:)``).
    /// A fault that survives it keeps the manual button and stays fail-loud.
    private var autoRecoveryAttempted = false
    private var foregroundResumeRequested = false
    private var backgroundParkRequested = false
    var hasHarness: Bool { harness != nil }
    var canSend: Bool {
        harness != nil && cachedPreview.gate.allowsSend(into: sessionID) && transcriptReady
            && !eventStreamRecovering && !busy && !parked && !hostLifecycleTransition
            && !isReloadingSession && pcOnline
    }
    /// W1: a local send is always accepted into the durable outbox, even while
    /// the engine is starting, a turn is running, or a projection is painted.
    /// The engine phase decides delivery, never admission. The PC backend keeps
    /// its existing online/ready gate.
    var canAcceptSend: Bool {
        if pcRuntime != nil { return canSend }
        return !isReloadingSession
    }
    /// The three W1-B states are independent; this is the engine half.
    var enginePhase: ChatEnginePhase {
        ChatStatePolicy.enginePhase(
            hostPresent: host != nil,
            startInProgress: isStartingEngine,
            needsReset: engineNeedsReset,
            failed: failedHost != nil,
            parked: parked)
    }
    var canStartBySending: Bool {
        // A PC workspace only sends into an already-open session; it has no
        // local host to boot on the first keystroke.
        if pcRuntime != nil { return false }
        return ChatEngineLifecycle.canStartBySending(hostIsStopped: host == nil,
                                                     busy: busy,
                                                     parked: parked,
                                                     hostLifecycleTransition: hostLifecycleTransition)
    }
    private var pcOnline: Bool { pcRuntime.map { $0.connection().isOnline } ?? true }
    private(set) var modelProviderIssue: String? = "请先配置模型服务和 API Key"

    func refreshModelProviderReadiness() {
        let settings = PhoneModelProviderSettings.shared
        do {
            guard let profile = try settings.load().selected else {
                modelProviderIssue = "请先配置模型服务和 API Key"
                return
            }
            switch try settings.apiKeyStatus(for: profile.id) {
            case .present: modelProviderIssue = nil
            case .missing: modelProviderIssue = "请先配置模型服务的 API Key"
            case .unreadable: modelProviderIssue = "无法读取 API Key，请解锁设备后重试"
            }
        } catch {
            modelProviderIssue = "无法读取模型服务配置，请检查设置"
        }
    }

    var displayStatus: String {
        if eventStreamRecovering { return "重新同步中" }
        if isHostRecovering { return "恢复中" }
        if parked { return "已暂停" }
        if host == nil { return "已停止" }
        if isReloadingSession { return "重新加载中" }
        if userFacingError != nil || hostState.lowercased().contains("fail") { return "失败" }
        if busy || hostLifecycleTransition { return "处理中" }
        if pendingQuestion != nil || pendingPermission != nil { return "等待回复" }
        if turnRunning { return "运行中" }
        if transcriptReady { return "就绪" }
        return "未连接"
    }
    var canSteer: Bool {
        harness != nil && sessionID != nil && transcriptReady && !eventStreamRecovering
            && turnRunning && !busy && !parked && !hostLifecycleTransition && !isReloadingSession
            && pcOnline
    }

    /// True while a park/resume/rebuild is in flight; the page shows
    /// 「引擎恢复中…」 instead of an English refusal.
    var isHostRecovering: Bool {
        ChatResumeRecovery.isRecovering(
            parked: parked,
            hostLifecycleTransition: hostLifecycleTransition,
            rebuilding: engineRebuildInProgress)
    }

    /// Waits out a park/resume/rebuild (or a scheduled D24 boot) before the
    /// switch worker runs the actual open. The optimistic target is already
    /// painted by then, so this is a wait on the existing single pending
    /// switch, not a second queue; `isStillWanted` drops it when a newer tap
    /// arrives. Returns false only when this switch was superseded.
    func waitForSessionSwitchLifecycle(isStillWanted: () -> Bool) async -> Bool {
        guard pcRuntime == nil else { return isStillWanted() }
        var announced = false
        while true {
            guard isStillWanted() else { return false }
            // A failed resume has already spent #80's one automatic rebuild.
            // Return so the caller can show the manual-restart error instead of
            // re-arming another resume from this wait loop.
            if engineNeedsReset, !engineRebuildInProgress { return true }
            // A parked host with no host and no rebuild/backoff cannot make
            // progress; let the caller report the unavailable engine.
            if parked, host == nil, !engineRebuildInProgress, backoffRetryTask == nil {
                return true
            }
            let gate = ChatResumeRecovery.sessionSwitchGate(
                parked: parked,
                hostLifecycleTransition: hostLifecycleTransition,
                rebuilding: engineRebuildInProgress,
                hostAvailable: host != nil,
                backoffScheduled: backoffRetryTask != nil)
            switch gate {
            case .runNow, .engineUnavailable:
                return true
            case .waitForRecovery:
                // A parked host has no scene event to wake it when the App is
                // already foreground (for example a resume cancelled by an
                // interruption). The tap is that wake-up. Never resume from the
                // background, for a failed engine, or over an in-flight resume.
                if parked, host != nil, appIsActive,
                   !hostLifecycleTransition, !engineRebuildInProgress {
                    await resumeParkedHost()
                    continue
                }
                if !announced {
                    announced = true
                    appendStatus("Session switch waiting for the engine to finish recovering")
                }
                try? await Task.sleep(for: .milliseconds(100))
            }
        }
    }

    /// Top-of-chat banner text while the engine is recovering.
    var recoveryBannerText: String? {
        ChatResumeRecovery.bannerText(
            parked: parked,
            hostLifecycleTransition: hostLifecycleTransition,
            rebuilding: engineRebuildInProgress,
            slow: resumeSlowNotice)
    }

    /// The light hint next to the banner for actions that were queued.
    var recoveryQueuedHint: String? {
        if pendingSessionSwitch != nil { return ChatResumeRecovery.queuedSessionHint }
        if queuedSendCount > 0 {
            return ChatResumeRecovery.queuedPromptHint
        }
        return nil
    }

    /// The composer accepts a send while recovering and queues it. This is a
    /// separate predicate from `canSend`: the message is not sent yet. The
    /// phone's park/resume/rebuild state does not exist for a PC backend, which
    /// has no local Worker to wait for.
    var canQueuePromptDuringRecovery: Bool {
        pcRuntime == nil
            && (ChatResumeRecovery.shouldQueuePrompt(
                parked: parked,
                hostLifecycleTransition: hostLifecycleTransition,
                rebuilding: engineRebuildInProgress)
                || (host == nil && backoffRetryTask != nil))
            && !isReloadingSession
    }
    private var pumpTask: Task<Void, Never>?
    private var hostEventTask: Task<Void, Never>?
    private var lastSeq: UInt64?
    /// Last durable seq carried by the cached transcript snapshot read for a
    /// session. The draft evidence line reports it without another disk read.
    private var cachedSnapshotLastSeq: [String: UInt64] = [:]
    /// Supersedes an off-main cache read whose apply would be stale.
    @ObservationIgnored private var cachedRestoreGeneration = 0
    private var trajectoryThroughSeq: Int?
    private var trajectoryBeforeSeq: Int?
    private var trajectoryRefreshTask: Task<Void, Never>?
    private(set) var lastCommandExecution: NativeCommandExecution?

    func clearError() { userFacingError = nil }

    /// Starts the optimistic half of a drawer switch: the target title/row is
    /// drawn at once, a scheduled auto-reload is cancelled, and the old error
    /// line is cleared. The switch worker owns the actual open.
    @discardableResult
    func beginSessionSwitch(sessionID: String, title: String) -> Int {
        cancelSessionReload()
        sessionSwitchGeneration &+= 1
        let pending = HomeDrawerSwitchPolicy.Pending(
            target: HomeDrawerSwitchPolicy.Session(id: sessionID, title: title),
            generation: sessionSwitchGeneration)
        pendingSessionSwitch = pending
        isSessionSwitchWorkStarted = false
        clearError()
        return pending.generation
    }

    /// Records that the worker for `generation` really began. The delayed pill
    /// starts its timer here, so the 0.22s drawer close is not counted as load
    /// time. A stale generation cannot start a newer tap's timer.
    @discardableResult
    func markSessionSwitchWorkStarted(_ generation: Int) -> Bool {
        guard isSessionSwitchCurrent(generation) else { return false }
        isSessionSwitchWorkStarted = true
        return true
    }

    /// True while `generation` is still the last tap. A new tap bumps it, so an
    /// in-flight open abandons at the next `isStillWanted` checkpoint.
    func isSessionSwitchCurrent(_ generation: Int) -> Bool {
        guard let pendingSessionSwitch else { return false }
        return HomeDrawerSwitchPolicy.isLatest(generation, latest: pendingSessionSwitch.generation)
    }

    /// The switch reached its terminal state (success, failure, or stop): stop
    /// painting the pending target. Stale generations are ignored.
    @discardableResult
    func finishSessionSwitch(_ generation: Int) -> Bool {
        guard isSessionSwitchCurrent(generation) else { return false }
        pendingSessionSwitch = nil
        isSessionSwitchWorkStarted = false
        return true
    }

    /// A failed optimistic switch keeps the old transcript/session but needs a
    /// visible, non-modal line. The chat page's existing error banner is that
    /// surface; the drawer is not reopened.
    func reportSessionSwitchFailure(_ message: String) {
        let trimmed = message.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }
        userFacingError = trimmed
        statusLine = trimmed
        Self.persistStatus("error: \(NativeLogRedaction.value(trimmed))")
    }

    /// The composer surfaces this text in its own notice row; the page-level
    /// banner must not repeat it.
    func dismissCommandsError() { commandsError = nil }

    /// Read the active Worker catalog and this Session's durable permission fold.
    /// Missing Remote support stays explicit instead of being replaced by a local default.
    func refreshAccessModes() async {
        accessModeRefreshGeneration &+= 1
        let generation = accessModeRefreshGeneration
        guard let sessionID else {
            availableAccessModes = []
            currentAccessMode = nil
            accessModeLoading = false
            accessModeError = "本地引擎还没启动,启动之后才能看权限。"
            return
        }
        accessModeLoading = true
        accessModeError = nil
        // A fresh session's permission fold can lag its open by a moment; read
        // again on a short backoff instead of asking the user to tap retry.
        let retryDelaysMs: [UInt64] = [0, 500, 1_000, 2_000, 4_000, 8_000]
        for delay in retryDelaysMs {
            if delay > 0 {
                try? await Task.sleep(nanoseconds: delay * 1_000_000)
            }
            guard generation == accessModeRefreshGeneration, self.sessionID == sessionID else { return }
            if await loadAccessModesOnce(sessionID: sessionID) {
                guard generation == accessModeRefreshGeneration, self.sessionID == sessionID else { return }
                accessModeLoading = false
                accessModeError = nil
                return
            }
        }
        guard generation == accessModeRefreshGeneration, self.sessionID == sessionID else { return }
        accessModeLoading = false
        availableAccessModes = []
        currentAccessMode = nil
        accessModeError = "暂时读不到权限，打开菜单会自动再试。"
    }

    /// One read of the Worker catalog and the Session's permission fold.
    /// Returns false when either call fails or the fold has no current value.
    private func loadAccessModesOnce(sessionID: String) async -> Bool {
        do {
            let transport = try await transportForManagement()
            async let catalogCall = transport.call("permissionPresets/catalog", args: .object([:]))
            async let projectionCall = transport.call("session/projections", args: .object([
                "request": .object(["sessionId": .string(sessionID)]),
            ]))
            let (catalog, projections) = try await (catalogCall, projectionCall)
            guard self.sessionID == sessionID else { return false }
            projectionValues = projections["values"]
            availableAccessModes = (catalog["options"]?.arrayValue ?? []).compactMap { option in
                guard let id = option["value"]?.stringValue,
                      let name = option["name"]?.stringValue else { return nil }
                return NativeAccessMode(id: id, name: name,
                                        description: option["description"]?.stringValue)
            }
            guard let current = projections["values"]?["permissions"]?["currentValue"]?.stringValue else {
                return false
            }
            currentAccessMode = current
            return true
        } catch {
            return false
        }
    }

    /// Switch this Session using DSH's canonical `/permission` command, then
    /// verify the committed value through the Session projection.
    func selectAccessMode(_ id: String) async -> Bool {
        guard let sessionID else {
            accessModeError = "本地引擎还没启动,启动之后才能改权限。"
            return false
        }
        guard id.rangeOfCharacter(from: .whitespacesAndNewlines) == nil,
              availableAccessModes.contains(where: { $0.id == id }) else {
            accessModeError = "这一档现在选不了。"
            return false
        }
        do {
            let transport = try await transportForManagement()
            let response = try await transport.call("commands/execute", args: .object([
                "agentId": .string(sessionID),
                "line": .string("/permission \(id)"),
                "submittedAttachments": .array([]),
            ]))
            guard self.sessionID == sessionID else { return false }
            guard response["result"]?["kind"]?.stringValue == "success" else {
                accessModeError = "没改成这一档,再试一次。"
                return false
            }
            await refreshAccessModes()
            return self.sessionID == sessionID && currentAccessMode == id
        } catch {
            guard self.sessionID == sessionID else { return false }
            accessModeError = "没读到权限,再试一次。"
            return false
        }
    }

    /// Fetch the command descriptors registered for this exact DSH session.
    /// Names and hints come from the Worker command registry, never a local list.
    func loadCommands() async {
        guard let sessionID else {
            availableCommands = []
            commandsError = "本地引擎还没启动,启动之后才能看命令。"
            return
        }
        commandsLoading = true
        defer { commandsLoading = false }
        do {
            let transport = try await transportForManagement()
            let response = try await transport.call("commands/list", args: .object([
                "agentId": .string(sessionID),
            ]))
            guard self.sessionID == sessionID else { return }
            let rows = response.arrayValue
                ?? response["commands"]?.arrayValue
                ?? response["value"]?.arrayValue
                ?? []
            let parsedNames: [String] = rows.compactMap { $0["name"]?.stringValue }
            if !parsedNames.isEmpty {
                appendStatus("commands: \(parsedNames.count), goal=\(parsedNames.contains("goal") ? "yes" : "no")")
            }
            availableCommands = rows.compactMap { row in
                guard let name = row["name"]?.stringValue,
                      !name.isEmpty,
                      let description = row["description"]?.stringValue else { return nil }
                // `input` present means the command claims arguments; official
                // clients read `desc.input !== undefined` to decide claim vs a
                // bare detached execution on a menu pick.
                let input = row["input"].flatMap { $0 == .null ? nil : $0 }
                return NativeCommandDescriptor(name: name, description: description,
                                               inputHint: input?["hint"]?.stringValue,
                                               acceptsAttachments: input?["attachments"]?.boolValue ?? false,
                                               definitionID: row["definitionId"]?.stringValue,
                                               hasInput: input != nil)
            }
            commandsError = nil
        } catch {
            guard self.sessionID == sessionID else { return }
            availableCommands = []
            commandsError = "没执行成功,再试一次。"
        }
    }

    /// Execute one command admitted by the live DSH registry. Returned text is
    /// kept as a UI result; durable command/run and command/done records are
    /// separately refreshed into the trajectory ledger.
    @discardableResult
    func executeCommand(name: String, input: String = "",
                        attachments: [HarnessAttachment] = []) async -> NativeCommandExecution? {
        guard let sessionID, !parked, !hostLifecycleTransition,
              let descriptor = NativeCommandCatalog.resolve(name, in: availableCommands) else {
            commandsError = "这条命令现在用不了。"
            return nil
        }
        guard attachments.isEmpty || descriptor.acceptsAttachments else {
            commandsError = NativeCommandCatalog.attachmentRefusal(for: descriptor.name)
            return nil
        }
        let line = "/\(descriptor.name)" + (input.isEmpty ? "" : " \(input)")
        do {
            let transport = try await transportForManagement()
            let submittedAttachments: [JSONValue] = attachments.map { attachment in
                .object(["type": .string("image"), "mediaType": .string(attachment.mimeType),
                         "data": .string(attachment.data.base64EncodedString()), "name": .string(attachment.name)])
            }
            let response = try await transport.call("commands/execute", args: .object([
                "agentId": .string(sessionID),
                "line": .string(line),
                "submittedAttachments": .array(submittedAttachments),
            ]))
            guard self.sessionID == sessionID else { return nil }
            let result = response["result"] ?? .null
            guard let kind = result["kind"]?.stringValue else {
                commandsError = "The DSH command Remote returned no execution result."
                return nil
            }
            let execution = NativeCommandExecution(
                id: response["commandId"]?.stringValue ?? UUID().uuidString,
                name: descriptor.name, line: line, kind: kind,
                text: result["text"]?.stringValue)
            lastCommandExecution = execution
            commandsError = kind == "error" ? (execution.text ?? "Command failed.") : nil
            await refreshTrajectory()
            return execution
        } catch {
            guard self.sessionID == sessionID else { return nil }
            commandsError = "没执行成功,再试一次。"
            return nil
        }
    }

    /// Durable session journal entries in ascending DSH sequence order.
    /// The record envelope and payload are preserved for native detail views.
    func refreshTrajectory() async {
        guard let sessionID else {
            trajectoryEntries = []
            trajectoryHasMore = false
            trajectoryError = "Start a DSH session to read its trajectory."
            return
        }
        do {
            let transport = try await transportForManagement()
            let cursor = try await currentJournalCursor(sessionID: sessionID, transport: transport)
            guard self.sessionID == sessionID else { return }
            guard cursor >= 0 else {
                trajectoryEntries = []
                trajectoryThroughSeq = nil
                trajectoryBeforeSeq = nil
                trajectoryHasMore = false
                trajectoryError = nil
                return
            }
            let request: [String: JSONValue] = [
                "address": .object(["kind": .string("session"), "sessionId": .string(sessionID)]),
                "throughSeq": .number(Double(cursor)),
                "maxMessages": .number(60),
            ]
            let page = try await transport.call("session/page", args: .object(["request": .object(request)]))
            guard self.sessionID == sessionID else { return }
            let events = (page["records"]?.arrayValue ?? []).compactMap { $0["event"] }
            let fresh = Self.trajectoryEntries(from: events, sessionID: sessionID)
            let hadOlderLoaded = trajectoryBeforeSeq != nil && trajectoryEntries.count > fresh.count
            var byID = Dictionary(uniqueKeysWithValues: trajectoryEntries.map { ($0.id, $0) })
            for entry in fresh { byID[entry.id] = entry }
            trajectoryEntries = byID.values.sorted { $0.seq < $1.seq }
            trajectoryThroughSeq = cursor
            trajectoryHasMore = hadOlderLoaded || (page["hasMore"]?.boolValue ?? false)
            trajectoryBeforeSeq = events.compactMap { $0["seq"]?.intValue }.min()
            trajectoryError = nil
        } catch {
            guard self.sessionID == sessionID else { return }
            trajectoryError = error.localizedDescription
        }
    }

    /// Prepend one older page from the authoritative Session journal.
    func loadEarlierTrajectory() async {
        guard trajectoryHasMore, let sessionID, let throughSeq = trajectoryThroughSeq,
              let beforeSeq = trajectoryBeforeSeq else { return }
        do {
            let transport = try await transportForManagement()
            let page = try await transport.call("session/page", args: .object(["request": .object([
                "address": .object(["kind": .string("session"), "sessionId": .string(sessionID)]),
                "throughSeq": .number(Double(throughSeq)),
                "beforeSeq": .number(Double(beforeSeq)),
                "maxMessages": .number(60),
            ])]))
            guard self.sessionID == sessionID else { return }
            let events = (page["records"]?.arrayValue ?? []).compactMap { $0["event"] }
            guard let nextBeforeSeq = events.compactMap({ $0["seq"]?.intValue }).min(),
                  nextBeforeSeq < beforeSeq else {
                trajectoryHasMore = false
                trajectoryError = "The DSH history page did not advance before seq \(beforeSeq)."
                return
            }
            let older = Self.trajectoryEntries(from: events, sessionID: sessionID)
            let existingIDs = Set(trajectoryEntries.map(\.id))
            trajectoryEntries = (older.filter { !existingIDs.contains($0.id) } + trajectoryEntries)
                .sorted { $0.seq < $1.seq }
            trajectoryBeforeSeq = nextBeforeSeq
            trajectoryHasMore = page["hasMore"]?.boolValue ?? false
            trajectoryError = nil
        } catch {
            guard self.sessionID == sessionID else { return }
            trajectoryError = error.localizedDescription
        }
    }

    /// Reload the committed MCP grants into the live policy after the native
    /// editor changes a route or credential.
    func refreshMCPAccessPolicy() {
        PhoneMCPAccessSettings.shared.apply(to: mcpAccessPolicy)
    }

    /// The current workspace backend. PHONE-ONLY in this unit: D2 inserts a
    /// second backend here (or a factory keyed by `BackendID`) without the 78
    /// `ChatModel.shared` sites changing.
    @ObservationIgnored private lazy var phoneBackend: PhoneWorkspaceBackend = {
        PhoneWorkspaceBackend(
            displayName: "本机",
            lifecycle: PhoneWorkspaceBackendLifecycle(
                // Keep the App's scene-phase methods as the only lifecycle state
                // owners: they carry `parked`, `hostLifecycleTransition`, the
                // watchdog, background-task release and the post-resume
                // running-state reconcile. The seam never calls the host
                // directly. D2 can route `scenePhaseChanged` through this same
                // object without introducing a second state source.
                pause: { [weak self] in
                    guard let self, let host = self.host else { throw ProbeHostError.notStarted }
                    await self.parkHost(host)
                },
                resume: { [weak self] in
                    guard let self, let host = self.host else { throw ProbeHostError.notStarted }
                    await self.resumeHost(host)
                },
                startKeepAlive: { [weak self] in
                    guard let self else { throw ProbeHostError.notStarted }
                    guard self.host != nil else { throw ProbeHostError.notStarted }
                    guard !self.keepingAlive else { return }
                    self.beginBackgroundTask()
                    do {
                        try self.beginKeepAlive()
                    } catch {
                        self.endBackgroundTask()
                        throw error
                    }
                },
                stopKeepAlive: { [weak self] in
                    guard let self, self.keepingAlive else { return }
                    self.endKeepAlive()
                    self.endBackgroundTask()
                }),
            transport: { [weak self] in
                guard let self, let host = self.host else { throw ProbeHostError.notStarted }
                return try await host.makeTransport()
            },
            harness: { [weak self] in
                guard let self else { throw ProbeHostError.notStarted }
                if let harness = self.harness { return harness }
                guard let host = self.host else { throw ProbeHostError.notStarted }
                let harness = try await host.harness()
                self.harness = harness
                return harness
            })
    }()

    var workspaceBackend: any WorkspaceBackend {
        if let pcRuntime { return pcRuntime.backend }
        return phoneBackend
    }

    /// Returns the current backend's DSH RPC transport for session-management
    /// surfaces. Today the backend is always the phone host.
    func transportForManagement() async throws -> any DSHRemoteTransport {
        try await workspaceBackend.transport()
    }

    let workspaceRoot: URL = ChatHostConfiguration.workspaceRoot()

    private var materializedWorkspace: URL {
        workspaceRoot.appendingPathComponent("materialized", isDirectory: true)
            .appendingPathComponent("workspace", isDirectory: true)
    }

    /// The materialized workspace directory: what the browser lists and the
    /// PAGE surface serves from `pdsh-page://<session>/...`.
    var workspaceDirectoryURL: URL { materializedWorkspace }

    /// A file's owning workspace: the page origin must be that workspace's
    /// directory, and the path must be relative to it.
    struct PageWorkspaceOwner {
        let sessionID: String
        let relativePath: String
    }

    /// Finds the workspace that owns `relativePath` (relative to
    /// `/dsh/workspace`) and a session of it. The longest workspace directory
    /// wins; a workspace registered at `/dsh/workspace` owns every path.
    func pageWorkspaceOwner(for relativePath: String) -> PageWorkspaceOwner? {
        let workspaces = DSHManagementModel.shared.workspaces.map {
            (path: $0.path, sessionIDs: $0.sessionIDs)
        }
        guard let owner = PDSHPageWorkspaceMap.owner(relativePath: relativePath,
                                                    workspaces: workspaces) else {
            return nil
        }
        return PageWorkspaceOwner(sessionID: owner.sessionID,
                                  relativePath: owner.relativePath)
    }

    /// sessionID → the materialized directory its page origin serves. The
    /// host supports several workspaces (`workspace/create`, `workspace/follow`),
    /// and each record's `path` is its sessions' cwd: `/dsh/workspace/proj2`
    /// serves `materialized/workspace/proj2`, so two workspaces with the same
    /// file name do not read each other's bytes. A session the host does not
    /// list stays unmapped (the handler then refuses the URL).
    func pageWorkspaceMap() -> [String: URL] {
        let root = workspaceDirectoryURL
        var map = PDSHPageWorkspaceMap.directories(
            root: root,
            workspaces: DSHManagementModel.shared.workspaces.map {
                (path: $0.path, sessionIDs: $0.sessionIDs)
            })
        if let sessionID = currentSessionID, map[sessionID] == nil {
            map[sessionID] = root
        }
        return map
    }

    private var materializedHome: URL {
        workspaceRoot.appendingPathComponent("materialized", isDirectory: true)
            .appendingPathComponent("home", isDirectory: true)
    }

    // MARK: Lifecycle

    private struct HostLaunch {
        let host: PhoneDSHHost
        let budgets: BudgetTable
        let selectedProfile: ProviderProfile?
        let egressHosts: Set<String>
        let resumeWatchdogTimeout: TimeInterval
    }

    /// Phase A of the engine-first launch (PLAN §2.1): open and verify the Bot
    /// SQLite store and prepare the composition **without touching the host**.
    /// It does not consult execution eligibility or the anchor, and it is
    /// idempotent: the launch orchestrator calls it first, the Bot page may
    /// retry it, and a later engine start finds the prepared composition.
    /// A failure is visible through `botRuntimeState` / `botRuntimeIssue`; it
    /// raises no engine error banner here (the silent launch rule).
    func prepareBotRuntimeAtLaunch() async -> BotRuntimeComposition? {
        guard await prepareBotRuntime(reportingFailure: false) else { return nil }
        return botLaunch?.composition
    }

    private func prepareBotRuntime() async -> Bool {
        await prepareBotRuntime(reportingFailure: !isSilentLaunch)
    }

    private func prepareBotRuntime(reportingFailure: Bool) async -> Bool {
        if let launch = botLaunch {
            if botListenerSupervisor == nil {
                botListenerSupervisor = BotMCPListenerSupervisor(listener: launch.composition)
            }
            botRuntimeState = launch.composition.state
            return true
        }
        // Single flight: the launch orchestrator (phase A, for the Bot page)
        // and the silent engine boot both prepare at launch. Each used to pass
        // the `botLaunch == nil` check above, suspend on the store open and
        // build its own composition; the page kept the first one, the host
        // bound the second, and every Bot send hit the never-connected
        // planner (`unavailable`, 「待发送」 forever). Later callers join the
        // preparation already in flight.
        if let inFlight = botPrepareTask {
            let ok = await inFlight.value
            if !ok, reportingFailure, case .failed(let text) = botRuntimeState { reportError(text) }
            return ok
        }
        let task = Task { @MainActor [weak self] () -> Bool in
            guard let self else { return false }
            return await self.buildBotRuntime(reportingFailure: reportingFailure)
        }
        botPrepareTask = task
        let ok = await task.value
        botPrepareTask = nil
        return ok
    }

    private func buildBotRuntime(reportingFailure: Bool) async -> Bool {
        botRuntimeState = .preparing
        do {
            // Opening and verifying the SQLite store must not run on the main
            // actor: the old synchronous call stalled the first frame on a
            // large history (W1-E).
            let store = try await Task.detached(priority: .utility) {
                try SQLiteDomainStore.applicationSupport()
            }.value
            let launch = try await BotRuntimeComposition.prepare(store: store, workspaceRoot: workspaceRoot)
            launch.composition.onStateChange = { [weak self] state in
                self?.botRuntimeState = state
            }
            launch.composition.onTransportStallRestart = { [weak self] botID in
                guard let self else { return false }
                return await self.restartStalledWorkerForBot(botID: botID)
            }
            launch.composition.onBotDeletedQuotaReclaim = { [weak self] _, baselineVFSRefusals in
                Task { @MainActor [weak self] in
                    await self?.reclaimDeletedBotQuotaIfPressured(
                        baselineVFSRefusals: baselineVFSRefusals
                    )
                }
            }
            botLaunch = launch
            botListenerSupervisor = BotMCPListenerSupervisor(listener: launch.composition)
            botRuntimeState = launch.composition.state
            return true
        } catch {
            botRuntimeState = .failed("Bot 启动失败：\(error.localizedDescription)")
            if reportingFailure {
                reportError("Bot 启动失败：\(error.localizedDescription)")
            } else {
                Self.persistStatus("bot runtime prepare failed (launch): \(NativeLogRedaction.error(error))")
            }
            return false
        }
    }

    /// Retry the Bot half after a visible disconnect. When the engine needs a
    /// user-acknowledged reset (including when a failed resume still holds the
    /// old Host), restart the engine instead of rebinding the dead Host;
    /// otherwise rebind a running Host or attempt a normal engine start.
    func retryBotRuntime() async {
        if engineNeedsReset {
            await restartEngine()
        } else if let composition = botLaunch?.composition, host != nil {
            await composition.retry()
            botRuntimeState = composition.state
        } else {
            await start()
        }
    }

    private func restartStalledWorkerForBot(botID: String) async -> Bool {
        guard let host, !parked, !hostLifecycleTransition, !engineRebuildInProgress else {
            return false
        }
        let busySnapshot = currentBusyTurnSnapshot()
        guard busySnapshot.allowsTransportStallRestart(for: botID) else {
            Self.appendDiagnostic(
                "bot-stall-restart deferred: bot=\(botID) mainBusy=\(busySnapshot.mainChatTurnRunning) busyBots=\(busySnapshot.busyBotIDs.count)"
            )
            return false
        }
        Self.appendDiagnostic("bot-stall-restart start: bot=\(botID)")
        do {
            try await host.plannedRestart(
                reason: "bot-transport-stall:\(botID)",
                drainTimeout: 1.5
            )
            appendStatus("Worker restarted after bot transport stall (\(botID))")
            return true
        } catch {
            Self.appendDiagnostic(
                "bot-stall-restart failed: bot=\(botID) err=\(NativeLogRedaction.error(error))"
            )
            return false
        }
    }

    private var lastVFSQuotaReclaimAt: Date?
    private var vfsQuotaReclaimInFlight = false
    private var vfsRefusalPressureEvaluator = VFSRefusalPressureEvaluator()
    private var vfsRefusalReportLimiter = VFSRefusalReportLimiter()
    private var vfsRefusalRecoveryInFlight = false

    /// Enumerates VFS subtrees under `materialized/` that belong to deleted
    /// `agent-*` Bots no longer present in `BotProfileStore`. Never touches
    /// active Bots, the legacy `main` directory, or `--dsh-workspace--`.
    nonisolated static func orphanedBotVFSPaths(
        workspaceRoot: URL,
        profileStore: BotProfileStore
    ) async -> [String] {
        guard let roster = try? await profileStore.roster(),
              !roster.bots.isEmpty else {
            return []
        }
        let activeIDs = Set(roster.bots.map(\.id))
        let fm = FileManager.default
        let materialized = workspaceRoot.appendingPathComponent("materialized", isDirectory: true)
        var paths: [String] = []

        let sessionsPrefix = "--dsh-workspace-.dshbot-agents-"
        let sessionsSuffix = "--"
        let sessionsRoot = materialized
            .appendingPathComponent("home/sessions", isDirectory: true)
        if let entries = try? fm.contentsOfDirectory(atPath: sessionsRoot.path) {
            for entry in entries {
                guard entry.hasPrefix(sessionsPrefix),
                      entry.hasSuffix(sessionsSuffix) else { continue }
                let botID = String(entry.dropFirst(sessionsPrefix.count).dropLast(sessionsSuffix.count))
                guard botID.hasPrefix("agent-"), !activeIDs.contains(botID) else { continue }
                paths.append("/dsh/home/sessions/\(entry)")
            }
        }

        let agentsRoot = materialized
            .appendingPathComponent("workspace/.dshbot/agents", isDirectory: true)
        if let entries = try? fm.contentsOfDirectory(atPath: agentsRoot.path) {
            for entry in entries {
                guard entry.hasPrefix("agent-"), !activeIDs.contains(entry) else { continue }
                paths.append("/dsh/workspace/.dshbot/agents/\(entry)")
            }
        }

        let projRoot = materialized
            .appendingPathComponent("home/storages/session_projcache/sessions", isDirectory: true)
        if let entries = try? fm.contentsOfDirectory(atPath: projRoot.path) {
            for entry in entries where entry.hasPrefix("gb-agent-") && entry.hasSuffix(".json") {
                let stem = String(entry.dropFirst("gb-".count).dropLast(".json".count))
                let parts = stem.split(separator: "-")
                guard parts.count >= 2, parts[0] == "agent" else { continue }
                let botID = "agent-\(parts[1])"
                guard !activeIDs.contains(botID) else { continue }
                paths.append("/dsh/home/storages/session_projcache/sessions/\(entry)")
            }
        }

        return paths.sorted()
    }

    private func reclaimDeletedBotQuotaIfPressured(baselineVFSRefusals: UInt64? = nil) async {
        guard let host else { return }
        if parked, let profileStore = botLaunch?.composition.profileStore {
            let orphans = await Self.orphanedBotVFSPaths(
                workspaceRoot: workspaceRoot,
                profileStore: profileStore
            )
            if !orphans.isEmpty {
                _ = try? await host.pruneVFSPathsWhenParked(orphans)
            }
            return
        }
        let d = await host.diagnostics()
        let used = d.budget?.sessionBytesUsed ?? 0
        let limit = d.budget?.table.sessionBytes ?? 0
        let pressured = vfsRefusalPressureEvaluator.shouldReclaimAfterOperation(
            baselineRefusals: baselineVFSRefusals,
            currentRefusals: d.vfsRefusals,
            sessionBytesUsed: used,
            sessionBytesLimit: limit
        )
        guard pressured else { return }
        await triggerVFSQuotaReclaimRestart(reason: "bot-delete-reclaim-quota")
    }

    private func recoverFromSessionQuotaRefusalIfOrphansExist() async {
        guard !vfsRefusalRecoveryInFlight else { return }
        vfsRefusalRecoveryInFlight = true
        defer { vfsRefusalRecoveryInFlight = false }
        guard let profileStore = botLaunch?.composition.profileStore else { return }
        let orphans = await Self.orphanedBotVFSPaths(
            workspaceRoot: workspaceRoot,
            profileStore: profileStore
        )
        if !orphans.isEmpty {
            await triggerVFSQuotaReclaimRestart(reason: "vfs-enospc-reclaim")
        } else {
            reportError("本地会话存储空间已满，请删除不再使用的 Bot 或清理历史会话后重试。")
        }
    }

    private func triggerVFSQuotaReclaimRestart(reason: String) async {
        guard let host, !parked, !vfsQuotaReclaimInFlight else { return }
        guard currentBusyTurnSnapshot().allowsMaintenanceRestart else {
            Self.appendDiagnostic("vfs-quota-reclaim restart deferred: active turn in flight (reason=\(reason))")
            return
        }
        let now = Date()
        if let last = lastVFSQuotaReclaimAt, now.timeIntervalSince(last) < 60 {
            return
        }
        vfsQuotaReclaimInFlight = true
        lastVFSQuotaReclaimAt = now
        defer { vfsQuotaReclaimInFlight = false }
        Self.appendDiagnostic("vfs-quota-reclaim restart: reason=\(reason)")
        do {
            try await host.plannedRestart(reason: reason, drainTimeout: 2.0)
            appendStatus("Reclaimed inactive Bot storage (\(reason))")
        } catch {
            Self.appendDiagnostic(
                "vfs-quota-reclaim restart failed: reason=\(reason) err=\(NativeLogRedaction.error(error))"
            )
        }
    }

    private func attachBotRuntime(to host: PhoneDSHHost) async {
        guard let composition = botLaunch?.composition else { return }
        do {
            try await composition.start(host: host)
            botRuntimeState = composition.state
            startBotTurnPolling()
        } catch {
            botRuntimeState = composition.state
            reportError("Bot 大脑连接失败：\(error.localizedDescription)")
        }
    }

    /// PC startup: no host to boot. Restore the last PC transcript from its
    /// scoped snapshot and re-open the remembered session once the relay
    /// connection is online. A PC that is offline keeps the page on the PC
    /// segment; it never falls back to the phone backend.
    private func startPCModel() async {
        guard let pcRuntime else { return }
        // The cache is the only thing a cold start can show before the relay
        // answers, so it is restored **before** the online check (review of
        // PR #98, problem B): offline used to return here with a blank page.
        if case .connecting = pcRuntime.connection() {
            statusLine = "正在连接电脑…"
        } else if !pcRuntime.connection().isOnline {
            statusLine = "电脑离线"
        }
        restoreCachedTranscriptIfAvailable()
        // Resume the last PC session only if one is remembered; an empty PC
        // workspace waits for the drawer's 新会话 rather than silently
        // creating a session on the computer.
        let persisted = cachedPreview.previewSessionID
            ?? WorkspaceStorage.currentSessionID(for: pcRuntime.backendID)
        guard pcRuntime.connection().isOnline else {
            // Offline: keep the cached tail readable, but mark it as a preview
            // so sending stays refused and the live open still happens later.
            if let persisted { beginCachedPreview(for: persisted, statusLine: "离线 · 显示上次同步的对话") }
            return
        }
        guard !busy, sessionID == nil else { return }
        try? await pcRuntime.client.start()
        guard let persisted else {
            statusLine = "已连接电脑"
            return
        }
        await openManagedSession(id: persisted)
    }

    /// Observes the roster's live running flag. The Bot page and the DSH page
    /// live in one process, so the silent audio session must not stop while
    /// any Bot is still working. This is event-driven: the composition tick
    /// only calls back when `anyBotRunning` actually changes, so an idle Bot
    /// roster never wakes ChatModel on a timer.
    private func startBotTurnPolling() {
        guard let roster = botRuntime?.rosterModel else { return }
        roster.onAnyBotRunningChange = { [weak self] running in
            Task { @MainActor [weak self] in self?.applyBotTurnsRunning(running) }
        }
        applyBotTurnsRunning(roster.anyBotRunning)
    }

    private func applyBotTurnsRunning(_ running: Bool) {
        guard running != botTurnsRunning else { return }
        botTurnsRunning = running
        syncIdleTimer()
        if !running, !turnRunning, keepingAlive {
            Task { await self.finishBackgroundKeepAlive() }
        }
    }

    private func stopBotTurnPolling() {
        botRuntime?.rosterModel.onAnyBotRunningChange = nil
        botTurnsRunning = false
    }

    /// Boots the host and adopts the persisted session. Launching and sending
    /// may acknowledge one persisted `Failed` controller per process.
    func start(autoRecover: Bool = false) async {
        if !autoRecover { queuedPreparationPaused = false }
        if pcRuntime != nil {
            await startPCModel()
            return
        }
        await start(autoRecover: autoRecover, backoffRetry: false)
    }

    // MARK: Launch orchestration (host §10.2)

    /// PLAN §2.6: decide whether the phone engine starts at launch. True when
    /// the phone segment is selected, a durable Bot roster exists, or the send
    /// outbox / external admission journal holds work. The Bot roster is read
    /// before `prepare` bootstraps its first entry, so a fresh install with no
    /// Bot and no queued work stays engine-free.
    func shouldStartPhoneEngineAtLaunch(phoneSelected: Bool) async -> Bool {
        guard pcRuntime == nil else { return false }
        if phoneSelected { return true }
        if outboxNeedsDrain || queuedSendCount > 0 { return true }
        let pending = await externalAdmissions.sweptPendingRecords(
            nowMs: ExternalAdmissionJournal.nowMs())
        if !pending.isEmpty { return true }
        return await hasDurableBotRoster()
    }

    private func hasDurableBotRoster() async -> Bool {
        let directory = BotProfileStorage.directory()
        return await Task.detached(priority: .utility) {
            do {
                let store = BotProfileStore(directory: directory)
                return try await store.roster().bots.isEmpty == false
            } catch {
                return false
            }
        }.value
    }

    /// Phase A: everything that can paint before the engine exists (PLAN §2.1).
    /// The Bot store is prepared first (it provides the roster and persisted
    /// rows), then the session snapshot, then the outbox scan and one external
    /// admission pass. All of it is engine-free and idempotent.
    func prepareLaunchContentForWake(dispatchAdmissions: Bool = true) async {
        _ = await prepareBotRuntimeAtLaunch()
        guard !Task.isCancelled else { return }
        restoreCachedTranscriptIfAvailable()
        startOutboxStartupScanIfNeeded()
        if dispatchAdmissions { scheduleExternalAdmissionPass() }
    }

    /// Phase B: boot on behalf of the launch orchestrator. Silent: no
    /// `Booting the Worker…` status line and no user-facing error.
    func startForWake(_ reason: WakeReason) async {
        silentLaunchDepth += 1
        defer { silentLaunchDepth = max(0, silentLaunchDepth - 1) }
        await start()
    }

    /// Phase B: resume a parked host on behalf of the launch orchestrator.
    /// A resume owns the same silent visibility as a boot (host §10.2.6): the
    /// resume watchdog, its one automatic rebuild and the manual-restart
    /// fallback must not write a status line or raise a user error when the
    /// wake started them. The depth also covers the synchronous rebuild this
    /// method awaits; detached recovery tasks capture the flag separately.
    func resumeForWake(_ reason: WakeReason) async {
        silentLaunchDepth += 1
        defer { silentLaunchDepth = max(0, silentLaunchDepth - 1) }
        await resumeParkedHost()
    }

    /// Phase C: the consumers of the running engine are bound in order:
    /// Bot composition → DSH session → Bot MCP listener. The first two happen
    /// inside `start`/`resume` adoption; this heals the listener and reports
    /// whether the running Worker still carries the live endpoint.
    @discardableResult
    func prepareConsumersForWake() async -> Bool {
        guard let supervisor = botListenerSupervisor else { return true }
        _ = await supervisor.foregroundBecameActive()
        if !supervisor.hostEndpointIsCurrent {
            appendStatus("Launch: Bot MCP listener moved to a new port; the Worker needs a rebuild on the next foreground")
            return false
        }
        return true
    }

    /// Phase D step 1: the user's own queued sends.
    @discardableResult
    func drainOutboxForWake() async -> Bool {
        guard outboxNeedsDrain || queuedSendCount > 0 else { return false }
        await drainSendOutbox()
        return true
    }

    /// Phase D step 2: already admitted external requests.
    func runAdmissionPassForWake() async {
        await scheduleExternalAdmissionPass().value
    }

    /// Ends a granted wake window (push / BGTask). `parkMarginMs` is the
    /// latest stop point, not a mandatory wait: no turn parks immediately, a
    /// running turn gets the rest of the window, a foreground return releases
    /// the window without parking.
    func finishWakeLeaseWindow(deadlineMs: Int64) async {
        while true {
            switch LeaseWindowPolicy.action(
                isForeground: UIApplication.shared.applicationState == .active,
                turnInFlight: isTurnInFlight,
                nowMs: WakeLease.nowMs(),
                deadlineMs: deadlineMs) {
            case .releaseForeground:
                return
            case .parkNow:
                await parkForWakeDeadline()
                return
            case .wait:
                do { try await Task.sleep(nanoseconds: 200_000_000) } catch { return }
            }
        }
    }

    /// Park the host at lease deadline − `parkMarginMs`, before the OS window
    /// closes. The push callback calls this and only then ends its background
    /// task and completes the fetch.
    func parkForWakeDeadline() async {
        guard UIApplication.shared.applicationState == .background else { return }
        guard let host, !parked, !hostLifecycleTransition else { return }
        await parkHost(host)
    }

    /// Single authoritative busy-turn snapshot covering both main DSH chat and
    /// every active Bot session.
    func currentBusyTurnSnapshot() -> HostBusyTurnSnapshot {
        var busyBots = botLaunch?.composition.runningBotIDs() ?? []
        if busyBots.isEmpty && botTurnsRunning {
            // Preserve conservative busy state if roster cache lags the boolean.
            busyBots.insert("__bot__")
        }
        return HostBusyTurnSnapshot(
            mainChatTurnRunning: turnRunning,
            busyBotIDs: busyBots
        )
    }

    /// True while a turn (DSH or any Bot) owns the engine; the push callback
    /// uses its own keep-alive for that turn and parks at the deadline.
    var isTurnInFlight: Bool { currentBusyTurnSnapshot().hasAnyBusyTurn }

    /// The launch orchestrator owns the lease for exactly one wake.
    func clearWakeLease() {
        activeWakeLease = nil
        activeWakeReason = nil
    }

    private func start(autoRecover: Bool, backoffRetry: Bool) async {
        // Every start except the scheduled backoff retry is a new intent: it
        // supersedes any pending retry, including a manual tap.
        if !backoffRetry { cancelBackoffRetry() }
        guard !Task.isCancelled, host == nil, !busy else { return }
        guard executionEligible else {
            startDeferredUntilEligible = true
            return
        }
        startDeferredUntilEligible = false
        // A parked adoption belongs to a page that is now visible again; land
        // it before the new boot repaints anything.
        adoptDeferredTranscriptIfForeground()
        if engineNeedsReset, failedHost != nil {
            await restartEngine()
            return
        }
        busy = true
        isStartingEngine = true
        engineStartAttempts += 1
        defer { busy = false; isStartingEngine = false }
        guard await prepareBotRuntime() else { return }
        // Every Host build reads the Bot MCP URL into the Worker environment;
        // heal a reaped listener before that snapshot is taken.
        _ = await botListenerSupervisor?.willStartEngine()
        guard executionEligible, !Task.isCancelled else {
            startDeferredUntilEligible = !Task.isCancelled
            return
        }
        guard let launch = makeHostLaunch() else { return }
        hostResumeWatchdogTimeout = launch.resumeWatchdogTimeout
        // Show the last conversation from disk immediately; the engine boots
        // in the background and replaces it when the host history arrives.
        restoreCachedTranscriptIfAvailable()
        if isSilentLaunch {
            // PLAN §2.1 phase B: an orchestrator-owned boot shows no status line.
            appendStatus("Launch: booting the engine silently (reason=\"\(activeWakeReason?.rawValue ?? "none")\")")
        } else {
            statusLine = "Booting the Worker…"
            appendStatus("Booting the host (Worker bundle + image)…")
        }
        vfsRefusalPressureEvaluator.reset()
        vfsRefusalReportLimiter.reset()
        observeHost(launch.host)
        do {
            try await ADBMCPServer.shared.setWorkspaceDirectory(materializedWorkspace)
            await botLaunch?.composition.attachNativeMCP(PhoneNativeMCP.server)
            // Native preparation yields. Leaving foreground without a resident
            // keep-alive or a live wake lease is not permission to create WebContent.
            guard executionEligible, !Task.isCancelled else {
                hostEventTask?.cancel(); hostEventTask = nil
                anchor.shutdown()
                startDeferredUntilEligible = !Task.isCancelled
                if !isSilentLaunch {
                    statusLine = "消息已保存，等待回到 App 后继续"
                } else {
                    appendStatus("Launch: eligibility lost before WebContent creation; deferring the boot")
                }
                return
            }
            try await launch.host.start()
        } catch {
            Self.appendDiagnostic("host start failed: \(NativeLogRedaction.error(error))")
            // D24: a persisted backoff window is a healthy wait, not a failed
            // engine. Never show the red "引擎停了" line here; schedule one
            // retry just past the host's own deadline instead.
            if let phoneError = error as? PhoneDSHError,
               case .backoffNotElapsed(let deadline) = phoneError {
                hostEventTask?.cancel(); hostEventTask = nil
                scheduleBackoffRetry(for: deadline, launchInitiated: isSilentLaunch)
                return
            }
            backoffRetryAttempts = 0
            reportError("引擎停了：\(Self.condensed(String(describing: error)))")
            hostEventTask?.cancel(); hostEventTask = nil
            let state = await launch.host.state
            guard ChatEngineLifecycle.needsReset(afterStartIn: state) else {
                failedHost = nil
                engineNeedsReset = false
                return
            }
            failedHost = launch.host
            engineNeedsReset = true
            // The host failed its boot; release the page it created so the
            // next start does not stack a second WKWebView in the anchor.
            anchor.shutdown()
            if autoRecover, !autoRecoveryAttempted {
                autoRecoveryAttempted = true
                // The automatic rebuild runs after `start()` has returned, so
                // the depth from `startForWake` is already gone. Capture it
                // and keep the whole recovery silent when it came from an
                // orchestrator wake (host §10.2.6).
                let silentRecovery = isSilentLaunch
                Task { @MainActor [weak self] in
                    guard let self else { return }
                    if silentRecovery { self.silentLaunchDepth += 1 }
                    defer {
                        if silentRecovery {
                            self.silentLaunchDepth = max(0, self.silentLaunchDepth - 1)
                        }
                    }
                    await self.restartEngineWhenIdle()
                }
            }
            return
        }
        if !executionEligible, isSilentLaunch {
            hostEventTask?.cancel(); hostEventTask = nil
            try? await launch.host.stop()
            anchor.shutdown()
            return
        }
        await adoptRunningHost(launch.host,
                               budgets: launch.budgets,
                               selectedProfile: launch.selectedProfile,
                               egressHosts: launch.egressHosts)
    }

    /// Handle a persisted D24 window: retry once the deadline passes, but only
    /// for a near deadline and at most `ChatBackoffRetry.maximumAttempts`
    /// consecutive times. There is exactly one scheduled retry Task.
    ///
    /// `launchInitiated` keeps the whole retry silent: an orchestrator-owned
    /// launch shows no status line and raises no error even when the persisted
    /// window is far away or the attempts are exhausted.
    private func scheduleBackoffRetry(for deadline: Date, launchInitiated: Bool = false) {
        switch ChatBackoffRetry.decision(deadline: deadline,
                                         now: Date(),
                                         attempts: backoffRetryAttempts) {
        case .retry(let delay, let attempt):
            backoffRetryAttempts = attempt
            // PLAN §2.9 I2: the retry deadline is a host WakeDemand, not only a
            // process sleep. A suspend/kill no longer loses the retry.
            let dueAtMs = Int64(deadline.timeIntervalSince1970 * 1000)
            let seconds = max(1, Int(ceil(max(0, delay))))
            if !launchInitiated { statusLine = "引擎将在 \(seconds) 秒后自动启动" }
            appendStatus("Engine backoff: auto-start \(attempt)/\(ChatBackoffRetry.maximumAttempts) in \(String(format: "%.1f", delay)) s")
            backoffRetryTask?.cancel()
            let nanoseconds = UInt64(max(0, delay) * 1_000_000_000)
            backoffRetryTask = Task { @MainActor [weak self] in
                // Write the host-owned retry before the in-process fast path:
                // a kill between the two must leave the deadline on disk.
                await EngineLaunchOrchestrator.shared.upsertWakeDemand(
                    WakeDemand(source: .hostRetry, key: "engineBoot",
                               dueAtMs: dueAtMs, kind: .once, userVisible: false))
                try? await Task.sleep(nanoseconds: nanoseconds)
                guard !Task.isCancelled, let self else { return }
                self.backoffRetryTask = nil
                // A manual start or another path won the race; never stack a
                // second boot on top of it.
                guard self.host == nil, !self.busy, !self.parked else { return }
                if launchInitiated {
                    self.silentLaunchDepth += 1
                } else {
                    self.statusLine = "正在自动启动引擎…"
                }
                self.appendStatus("Engine backoff elapsed; retrying start()")
                await self.start(autoRecover: false, backoffRetry: true)
                if launchInitiated { self.silentLaunchDepth -= 1 }
                // A rebuild that hit the persisted Backoff window finishes
                // here; apply the queued session switch/prompts now.
                self.scheduleRecoveryQueueFlush()
            }
        case .waitForManualStart(let remaining):
            backoffRetryTask?.cancel(); backoffRetryTask = nil
            removeBackoffDemand()
            engineNeedsReset = true
            let seconds = max(1, Int(ceil(remaining)))
            if !launchInitiated { statusLine = "引擎将在 \(seconds) 秒后可启动，请稍后手动启动" }
            appendStatus("Engine backoff deadline is far away; automatic retry disabled")
        case .exhausted(let attempts):
            backoffRetryTask?.cancel(); backoffRetryTask = nil
            removeBackoffDemand()
            engineNeedsReset = true
            if launchInitiated {
                Self.persistStatus("Engine backoff exhausted (\(attempts)) during a silent launch")
            } else {
                reportError("引擎自动重试 \(attempts) 次仍未启动，请点击「重新启动引擎」")
            }
        }
    }

    private func cancelBackoffRetry() {
        backoffRetryTask?.cancel()
        backoffRetryTask = nil
        backoffRetryAttempts = 0
        removeBackoffDemand()
    }

    private func removeBackoffDemand() {
        Task { @MainActor in
            await EngineLaunchOrchestrator.shared.removeWakeDemand(
                source: .hostRetry, key: "engineBoot")
        }
    }

    /// hostRetries demand entry: the backoff deadline passed while the process
    /// was not running its sleep. Retry now, silently (this is not a user action
    /// waiting on the engine).
    func retryBackoffFromDemand() async {
        guard host == nil, !busy, !parked, !hostLifecycleTransition else { return }
        silentLaunchDepth += 1
        defer { silentLaunchDepth -= 1 }
        await start(autoRecover: false, backoffRetry: true)
        scheduleRecoveryQueueFlush()
    }

    /// host §10.3.5: mirror the earliest active DSH schedule into the host
    /// ledger through the existing `schedule/list` remote method. A failed
    /// refresh keeps the previous demand (it is not proof of "no task"); an
    /// empty page removes it.
    @discardableResult
    func refreshDshScheduleMirror() async -> Bool {
        guard pcRuntime == nil, engineHostState == .running else { return false }
        do {
            let client = try await workspaceBackend.transport()
            let result = try await client.call(
                "schedule/list",
                args: .object(["request": .object([
                    "active": .bool(true),
                    "limit": .number(1),
                ])]))
            let first = result["items"]?.arrayValue?.first
            guard let scheduledAt = first?["scheduledAt"]?.stringValue,
                  let dueAtMs = Self.epochMilliseconds(fromISO8601: scheduledAt) else {
                await EngineLaunchOrchestrator.shared.removeWakeDemand(
                    source: .dshSchedule, key: "schedule")
                return true
            }
            await EngineLaunchOrchestrator.shared.upsertWakeDemand(WakeDemand(
                source: .dshSchedule, key: "schedule", dueAtMs: dueAtMs,
                kind: .recurring, userVisible: false))
            return true
        } catch {
            Self.appendDiagnostic("dsh schedule mirror refresh failed: \(NativeLogRedaction.error(error))")
            return false
        }
    }

    private static func epochMilliseconds(fromISO8601 text: String) -> Int64? {
        let formatter = ISO8601DateFormatter()
        formatter.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        if let date = formatter.date(from: text) {
            return Int64((date.timeIntervalSince1970 * 1000).rounded())
        }
        formatter.formatOptions = [.withInternetDateTime]
        if let date = formatter.date(from: text) {
            return Int64((date.timeIntervalSince1970 * 1000).rounded())
        }
        return nil
    }

    /// hostRetries demand entry: the outbox settle deadline passed while the
    /// process was gone. Run the one settle pass now.
    func flushSettleFromDemand() async {
        outboxSettleTask?.cancel()
        outboxSettleTask = nil
        outboxSettleDeadline = nil
        scheduleRecoveryQueueFlush()
    }

    private func makeHostLaunch() -> HostLaunch? {
        guard let bundle = WorkerBundleLocator.bundle() else {
            reportError("引擎停了")
            return nil
        }
        // A background relaunch can have no connected scene. PLAN §2.4: carry
        // the anchor in an invisible window until a scene renders it back into
        // the RootView overlay. If even that leaves it out of a window (no
        // scene at all on this OS), the boot is refused as before.
        if !anchor.isInWindow {
            _ = OffscreenEngineWindow.shared.attach(anchor: anchor)
        }
        guard anchor.isInWindow else {
            reportError("页面还没进入窗口，请稍后重试")
            return nil
        }
        do {
            try FileManager.default.createDirectory(at: workspaceRoot, withIntermediateDirectories: true)
        } catch {
            reportError("无法创建会话工作区：\(error)")
            return nil
        }

        PhoneModelProviderSettings.shared.seedTonoCloudIfFresh()
        if ChatSettings.migrateLegacyDefaultEgressIfNeeded() {
            egressAllow = ChatSettings.egressAllow
        }
        let egressHosts = Self.egressHosts(from: egressAllow)
        // The provider document is the only model configuration authority.
        // It is read for every new host — including the rebuild a reset does —
        // so deleting or switching a service can never leave the previous
        // endpoint/key active in this process. A missing selection still boots
        // the complete Web surface: model calls fail later with the host
        // credential provider's unauthorized error, and Settings → 模型服务
        // stays reachable.
        var selectedProfile: ProviderProfile?
        var allowedModelHosts = Set<String>()
        var credentialProvider: any CredentialProvider = PhoneModelProviderSettings.shared
            .makeEgressOnlyCredentialProvider(egressAllowHosts: egressHosts)
        var environment: [String: String] = [
            // The host gateway injects the real key; the Worker never holds it.
            "DEEPSEEK_API_KEY": "phone-host-injects-key",
            "DSH_TELEMETRY_DISABLED": "1",
            // Caller bash timeouts still apply through its fused abort signal.
            // The independent Worker backstop must allow 1 GiB transfers.
            "PDSH_SHELL_TIMEOUT_MS": "3600000",
        ]
        do {
            let settings = PhoneModelProviderSettings.shared
            let snapshot = try settings.load()
            if let profile = snapshot.selected {
                var plan = ModelProviderLaunchPlan()
                try settings.apply(to: &plan, egressAllowHosts: egressHosts)
                selectedProfile = profile
                allowedModelHosts = plan.allowedModelHosts
                credentialProvider = plan.credentialProvider
                environment.merge(plan.environment) { _, new in new }
                modelName = profile.model
            } else {
                modelName = ""
            }
        } catch {
            modelName = ""
            appendStatus("Model service settings are invalid; booting without a model route: \(NativeLogRedaction.localizedError(error))")
        }
        var launchPlan = ModelProviderLaunchPlan(allowedModelHosts: allowedModelHosts,
                                                 credentialProvider: credentialProvider,
                                                 environment: environment)
        let searchPlan = WebSearchHostConfiguration.apply(to: &launchPlan,
                                                          modelProfile: selectedProfile)
        allowedModelHosts = launchPlan.allowedModelHosts
        credentialProvider = launchPlan.credentialProvider
        environment = launchPlan.environment
        searchLaunchWarning = searchPlan.warning
        if let warning = searchLaunchWarning {
            appendStatus("Web search: \(warning)")
        }
        PhoneMCPAccessSettings.shared.reconcile(materializedHome: materializedHome)
        let mcpPolicy = MCPHostConfiguration.apply(to: &launchPlan,
                                                   settings: .shared)
        if let endpoint = botLaunch?.composition.server.url {
            do {
                try mcpPolicy.grantBotRuntimeEndpoint(
                    endpoint, token: botLaunch?.composition.server.token)
            } catch {
                reportError("Bot MCP 出口配置失败：\(error.localizedDescription)")
                return nil
            }
        }
        mcpAccessPolicy = mcpPolicy
        // Hosted MCP connectors: reinstall each saved OAuth grant on this
        // launch's policy (docs/design-connectors-2026-11-24.md §5.4).
        MCPConnectorService.shared.installSources(into: mcpPolicy)
        allowedModelHosts = launchPlan.allowedModelHosts
        credentialProvider = launchPlan.credentialProvider
        environment = launchPlan.environment
        // Model POSTs keep the gateway's 429/5xx backoff; egress POSTs do not
        // (PR #1 review finding). Only the selected profile's standard model
        // endpoints are replay-safe, so expand its base URL here.
        let replaySafeModelEndpoints = selectedProfile?.endpointURL
            .map { PhoneDSHConfiguration.standardModelEndpoints(baseURL: $0) } ?? []
        // ChatHostConfiguration.makeProduction is the shared production
        // assembly (nativeMCP, Worker environment, timeouts, gateway inputs);
        // the E2E boots the same function instead of copying these values.
        var configuration = ChatHostConfiguration.makeProduction(
            workspaceRoot: workspaceRoot,
            bundle: bundle,
            // Budgets follow the device: the 12 GiB row is selected only at or
            // above 12 GiB (budgets.md §4).
            deviceTier: DeviceTier.forPhysicalMemory(ProcessInfo.processInfo.physicalMemory),
            allowedModelHosts: allowedModelHosts,
            egressAllowHosts: egressHosts,
            replaySafeModelEndpoints: replaySafeModelEndpoints,
            credentialProvider: credentialProvider,
            githubAgent: GitHubAgentSettings.configuration(),
            egressAuthorizer: mcpPolicy,
            workerEnvironment: environment.merging(botLaunch?.workerEnvironment ?? [:]) { _, new in new },
            // iphone_agent_run (UI-Venus over the TonoLink board) in front of the BLE tools, so one
            // native endpoint serves the phone task and Link tools such as light.set (native-mcp.md).
            nativeMCP: PhoneNativeMCP.server)
        configuration.officialDeepSeekWebCredentialProvider = searchPlan.officialDeepSeekWebCredentialProvider
        if let profileStore = botLaunch?.composition.profileStore {
            let root = workspaceRoot
            configuration.inactiveVFSPathsToPrune = {
                await Self.orphanedBotVFSPaths(workspaceRoot: root, profileStore: profileStore)
            }
        }
        if let endpointURL = selectedProfile?.endpointURL {
            configuration.gateway.modelProtocolBaseURLs.insert(endpointURL.absoluteString)
        }
        // One line states what the host actually enforces. The Worker's
        // published manifest can lag behind a rebuilt bundle; this is the
        // number the write path uses.
        appendStatus("Engine budgets: tier=\(configuration.deviceTier) "
            + "workspace=\(configuration.budgets.workspaceBytes / 1_048_576) MiB "
            + "vfs=\(configuration.budgets.vfsLogicalBytes / 1_048_576) MiB "
            + "single=\(configuration.budgets.singleFileBytes / 1_048_576) MiB "
            + "hot=\(configuration.budgets.wasiHotInstanceBytes / 1_048_576) MiB")
        // Publish the real read-only accelerators only when the linked Rust
        // library advertises them. Without the XCFramework `acceleratorNames`
        // is empty, so the host keeps advertising none instead of faking a
        // capability. `phone`/`ctx` are registered by the library but need an
        // injected PhoneToolBridge (there is no MCP bridge in this host yet),
        // so `channelAcceleratorNames` keeps them out of the host HELLO and the
        // EXEC_REQ whitelist instead of advertising commands that would exit 69.
        let capabilityBridge = PhoneCapabilityBridge()
        phoneCapabilityBridge = capabilityBridge
        let toolBridge = CompositePhoneToolBridge(
            office: OfficeToolBridge(presenter: OfficePresenter()),
            phone: capabilityBridge)
        let recordQuery = botLaunch.map { BotRecordPhoneAdapter(service: $0.composition.recordService) }
        let shell = PDSHShellProvider(materializedWorkspace: materializedWorkspace,
                                      materializedHome: materializedHome,
                                      toolBridge: toolBridge,
                                      recordQuery: recordQuery)
        // `phone record` is a Swift-side read-only bridge; it does not need the
        // linked Rust shell. Advertise `phone` whenever that bridge exists so a
        // verifier can read the record:// evidence it is promised even in a
        // build without the XCFramework.
        let hostAccelerators = PDSHShellProvider.advertisedAcceleratorNames(
            channel: shell.channelAcceleratorNames, hasRecordQuery: recordQuery != nil)
        if !shell.acceleratorNames.isEmpty {
            configuration.accelerators = shell
            if !hostAccelerators.isEmpty {
                configuration.acceleratorNames = hostAccelerators
            }
        }
        let sshProvider = SSHExecProvider(
            workspace: materializedWorkspace, home: materializedHome, fallback: shell,
            byteLimit: configuration.budgets.singleFileBytes,
            connections: { await SSHSettingsStore.shared.list() },
            resolve: { destination in try await SSHSettingsStore.shared.resolve(destination) })
        configuration.execProvider = ADBExecProvider(workspace: materializedWorkspace, fallback: sshProvider,
                                                      byteLimit: configuration.budgets.singleFileBytes)
        configuration.acceleratorNames = hostAccelerators + ["ssh", "scp", "adb"]
        let anchor = self.anchor
        let host = PhoneDSHHost(configuration: configuration, engineFactory: { configuration in
            await anchor.makeEngine(configuration)
        })
        botListenerSupervisor?.recordHostBuild()
        return HostLaunch(host: host,
                          budgets: configuration.budgets,
                          selectedProfile: selectedProfile,
                          egressHosts: egressHosts,
                          resumeWatchdogTimeout:
                            configuration.resumeBootReadyTimeout
                                + configuration.resumeHelloTimeout
                                + configuration.resumeVisibilityTimeout + 10)
    }

    private func restartEngineWhenIdle() async {
        var waited = 0
        while busy && waited < 40 {
            try? await Task.sleep(for: .milliseconds(50))
            waited += 1
        }
        await restartEngine()
    }

    private func ensureEngineRunning() async {
        guard pcRuntime != nil || executionEligible, host == nil, !busy else { return }
        await start(autoRecover: true)
    }

    /// The explicit user acknowledgement D14 requires before a persisted
    /// `Failed` controller may boot again.
    ///
    /// It stops the failed host and builds a new one with the current settings
    /// rather than reusing the failed instance: the host captures its provider
    /// credential, search plan, MCP policy and budget at construction, so a
    /// person who fixed an API key and retried would otherwise keep booting
    /// with the stale document. The persisted `Failed` state is still acked
    /// with `reset()` — the new host's first `start()` refuses it, so the
    /// engine is rebuilt and then reset — and the session is adopted through
    /// the same path a normal start uses.
    ///
    /// A failure that survives this stays fail-loud: the host is kept in
    /// ``failedHost`` and ``engineNeedsReset`` stays true.
    func restartEngine() async {
        cancelBackoffRetry()
        guard !busy else { return }
        // The manual button after a failed resume may still hold the Backoff
        // host. Treat it as the failed incarnation so the button really stops
        // it, clears its WKWebView and cold-boots a fresh one.
        if host != nil, engineNeedsReset {
            failedHost = host
            host = nil
        }
        guard host == nil else { return }
        guard let failed = failedHost else {
            await start()
            return
        }
        busy = true
        isStartingEngine = true
        engineStartAttempts += 1
        defer { busy = false; isStartingEngine = false }
        if isSilentLaunch {
            appendStatus("Restarting the engine silently (orchestrator recovery)")
        } else {
            statusLine = "Restarting the engine…"
        }
        appendStatus("User reset: clearing the persisted failed controller")
        do {
            try await failed.stop()
        } catch {
            reportError("引擎无法重新启动：\(Self.condensed(String(describing: error)))")
            return
        }
        anchor.shutdown()
        // Build the replacement first: `makeHostLaunch` can refuse (bundle
        // missing, anchor not in a window) and clearing the reset state before
        // that would drop the only path back to a working engine.
        guard await prepareBotRuntime() else { return }
        // Every Host build reads the Bot MCP URL into the Worker environment;
        // heal a reaped listener before that snapshot is taken.
        _ = await botListenerSupervisor?.willStartEngine()
        guard let launch = makeHostLaunch() else { return }
        hostResumeWatchdogTimeout = launch.resumeWatchdogTimeout
        failedHost = nil
        engineNeedsReset = false
        restoreCachedTranscriptIfAvailable()
        vfsRefusalPressureEvaluator.reset()
        vfsRefusalReportLimiter.reset()
        observeHost(launch.host)
        do {
            do {
                try await ADBMCPServer.shared.setWorkspaceDirectory(materializedWorkspace)
                await botLaunch?.composition.attachNativeMCP(PhoneNativeMCP.server)
                try await launch.host.start()
            } catch {
                let state = await launch.host.state
                guard ChatEngineLifecycle.needsReset(afterStartIn: state) else { throw error }
                try await launch.host.reset()
            }
        } catch {
            Self.appendDiagnostic("host reset failed: \(NativeLogRedaction.error(error))")
            reportError("引擎无法重新启动：\(Self.condensed(String(describing: error)))")
            hostEventTask?.cancel(); hostEventTask = nil
            let state = await launch.host.state
            failedHost = ChatEngineLifecycle.needsReset(afterStartIn: state) ? launch.host : nil
            engineNeedsReset = failedHost != nil
            return
        }
        await adoptRunningHost(launch.host,
                               budgets: launch.budgets,
                               selectedProfile: launch.selectedProfile,
                               egressHosts: launch.egressHosts)
    }

    /// Parses the comma-separated egress allow list the settings page stores.
    static func egressHosts(from list: String) -> Set<String> {
        Set(list.split(separator: ",")
            .map { $0.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() }
            .filter { !$0.isEmpty })
    }

    /// Replaces the painted transcript with a loaded history page, or parks it
    /// while the App is hidden.
    ///
    /// The row replacement is the expensive mutation: the fresh `LazyVStack`
    /// pass measures every row, and `.defaultScrollAnchor(.bottom)` forces the
    /// longest path. iOS charges that work to the scene-update budget even when
    /// nothing is visible (field evidence: iPhone 17 Pro, FRONTBOARD
    /// `0x8BADF00D`, main thread in `DisplayList.ViewUpdater.ViewCache.update`
    /// under `_UIHostingView.layoutSubviews`), so a background adoption waits
    /// for the next `.active`.
    private func adoptTranscript(rows: [ChatItem], hasMore: Bool, beforeSeq: Int?,
                                 throughSeq: Int?, hidesCachedTranscript: Bool) {
        transcriptGate.isForeground = isAppForeground
        if transcriptGate.takeAdoptionSlot() {
            applyAdoptedTranscript(rows: rows, hasMore: hasMore, beforeSeq: beforeSeq,
                                   throughSeq: throughSeq,
                                   hidesCachedTranscript: hidesCachedTranscript)
            return
        }
        pendingTranscriptAdoption = PendingTranscriptAdoption(
            sessionID: sessionID, items: rows, hasMore: hasMore, beforeSeq: beforeSeq,
            throughSeq: throughSeq, hidesCachedTranscript: hidesCachedTranscript)
        // Log only: the rows stay parked and the page is not invalidated.
        Self.appendDiagnostic("transcript adoption parked while backgrounded rows=\(rows.count)")
    }

    private func applyAdoptedTranscript(rows: [ChatItem], hasMore: Bool, beforeSeq: Int?,
                                        throughSeq: Int?, hidesCachedTranscript: Bool) {
        items = rows
        transcriptHasMore = hasMore
        transcriptBeforeSeq = beforeSeq
        transcriptThroughSeq = throughSeq
        if hidesCachedTranscript { isShowingCachedTranscript = false }
        persistTranscriptSnapshot()
    }

    /// Commits the parked adoption once, when the page is visible again. The
    /// scene-phase delivery calls this; `ChatPage` calls it too so a page that
    /// appears after a background launch cannot miss the one commit.
    ///
    /// Rows the event pump delivered while the App was hidden (the App can
    /// still execute in the background, e.g. on the Bot keep-alive or while a
    /// broken stream recovers) landed on the old transcript, which makes the
    /// parked snapshot older than the screen. Committing it would silently
    /// drop those rows, so the stale snapshot is replaced by a foreground
    /// re-read instead of being painted.
    func adoptDeferredTranscriptIfForeground() {
        guard let pending = pendingTranscriptAdoption else { return }
        transcriptGate.isForeground = isAppForeground
        guard transcriptGate.isForeground else {
            Self.appendDiagnostic("transcript adoption still parked: scene=\(appIsActive ? "active" : "inactive") app_state=\(UIApplication.shared.applicationState.rawValue)")
            return
        }
        pendingTranscriptAdoption = nil
        // The commit decision is taken exactly once, whether the snapshot is
        // applied or replaced by a fresh read.
        let snapshotIsCurrent = transcriptGate.beginParkedAdoptionCommit()
        // A parked page belongs to the session it was loaded for. A switch (or
        // a newer adoption) makes it stale; never paint it late.
        guard pending.sessionID == nil || pending.sessionID == sessionID else {
            Self.appendDiagnostic("transcript adoption dropped: parked for another session")
            return
        }
        guard snapshotIsCurrent else {
            Self.appendDiagnostic("transcript adoption superseded by live rows; re-reading")
            Task { [weak self] in
                await self?.resyncTranscriptAfterStaleParkedAdoption()
            }
            return
        }
        Self.appendDiagnostic("transcript adoption committed rows=\(pending.items.count)")
        flushStreamingText()
        streamDraftTracker.clearAll()
        applyAdoptedTranscript(rows: pending.items, hasMore: pending.hasMore,
                               beforeSeq: pending.beforeSeq,
                               throughSeq: pending.throughSeq,
                               hidesCachedTranscript: pending.hidesCachedTranscript)
    }

    /// Re-reads the transcript in the foreground after a parked adoption was
    /// superseded by rows delivered while the App was hidden. Reuses the
    /// event-pump recovery path: it loads the history, adopts the fresh rows
    /// (the gate is open now) and repositions the pump. A failure keeps the
    /// live rows on screen — still the fresher picture.
    private func resyncTranscriptAfterStaleParkedAdoption() async {
        guard let sessionID else { return }
        _ = try? await synchronizeInterruptedSession(sessionID: sessionID)
    }

    /// Adopts a host that has finished booting: opens the persisted (or a
    /// fresh) session, loads its history and starts the pumps.
    ///
    /// Shared by ``start()`` and ``restartEngine()`` so the user-reset path
    /// lands in exactly the state a normal boot produces.
    private func adoptRunningHost(_ newHost: PhoneDSHHost,
                                  budgets: BudgetTable,
                                  selectedProfile: ProviderProfile?,
                                  egressHosts: Set<String>) async {
        // I4: every new engine instance owes one ReadySweep. Announcing at
        // every exit of this adoption lets the orchestrator start that sweep
        // even when the boot came from a button or a recovery path.
        defer {
            announceEngineIncarnation()
            Task { @MainActor [weak self] in await self?.refreshDshScheduleMirror() }
        }
        cancelBackoffRetry()
        host = newHost
        // A fresh Host is a new engine instance: the ReadySweep merge key and
        // the launch policy both read this generation.
        engineIncarnation &+= 1
        await attachBotRuntime(to: newHost)
        failedHost = nil
        engineNeedsReset = false
        startedAt = Date()
        restartPolicyBudget = budgets
        resourceMeter.attach(host: newHost, budgets: budgets,
                             workspaceRoot: workspaceRoot,
                             logSink: { Self.appendDiagnostic($0) })
        resourceMeter.updateWorkspace(files: files)
        startRestartPolicyMonitor()
        do {
            let harness = try await newHost.harness()
            self.harness = harness
            let persistedSessionID = WorkspaceStorage.currentSessionID(for: .phone)
            let requestedSessionID = persistedSessionID.flatMap {
                DeviceSessionCoordinator.shared.isDeviceSession($0) ? nil : $0
            }
            if persistedSessionID != nil && requestedSessionID == nil {
                WorkspaceStorage.setCurrentSessionID(nil, for: .phone)
            }
            let session: HarnessSession
            var resumedSession = requestedSessionID != nil
            do {
                session = try await harness.openSession(HarnessSessionRequest(
                    sessionID: requestedSessionID, workspace: "/dsh/workspace"))
            } catch where ChatSessionBoot.isMissingRememberedSession(error, requested: requestedSessionID) {
                // The remembered session is gone from this engine (its Worker
                // data no longer has it). Retrying the same id fails every boot
                // and leaves queued sends waiting forever, so forget it and
                // start a fresh session; the old cached transcript is replaced.
                appendStatus("Remembered session is not in the engine; creating a new session")
                WorkspaceStorage.setCurrentSessionID(nil, for: .phone)
                resumedSession = false
                session = try await harness.openSession(HarnessSessionRequest(
                    sessionID: nil, workspace: "/dsh/workspace"))
            }
            resetSessionLedgers()
            self.sessionID = session.id
            WorkspaceStorage.setCurrentSessionID(session.id, for: .phone)
            lastSeq = nil
            let transport = try await newHost.makeTransport()
            if let selectedProfile {
                do {
                    try await selectProviderModel(selectedProfile, sessionID: session.id, transport: transport)
                } catch {
                    appendStatus("The provider model could not be selected for this session: \(NativeLogRedaction.localizedError(error))")
                }
            }
            let history: SessionHistory
            // A projection of another session may already be on screen while
            // this boot finishes; the engine session is still adopted, but the
            // viewed rows must not be replaced by the persisted session.
            let keepProjection = viewedSessionID != nil && viewedSessionID != session.id
            do {
                history = try await loadSessionHistory(sessionID: session.id,
                                                        transport: transport)
                if !keepProjection {
                    flushStreamingText()
                    streamDraftTracker.clearAll()
                    adoptTranscript(rows: history.items, hasMore: history.hasMore,
                                    beforeSeq: history.beforeSeq,
                                    throughSeq: history.throughSeq,
                                    hidesCachedTranscript: true)
                }
                turnStartTimes = history.turnFacts.starts
                turnEndReasons = history.turnFacts.endReasons
                turnEndTimes = history.turnFacts.ends
            } catch {
                if keepProjection {
                    appendStatus("The engine session history is not ready yet; the viewed projection stays on screen")
                } else {
                    reportError("会话已打开，但读取历史失败：\(Self.condensed(String(describing: error)))")
                    transcriptReady = false
                    refreshFiles()
                    // A park during this load is the evidence case: the host will
                    // resume, but nothing else re-opens the session. Retry only
                    // while the App is in front and the lifecycle is idle; the
                    // resume/Worker-restart triggers cover the other cases.
                    scheduleSessionReload(reason: "history load failed after adoption",
                                          delay: ChatSessionReload.retryDelay,
                                          requireForeground: true)
                }
                return
            }
            transcriptReady = true
            clearError()
            Task { await self.refreshGoal() }
            turnRunning = history.turnRunning
            // A session adopted mid-turn has no live `turn/start` to set these;
            // the durable facts do. Draft rows then carry the real turn and can
            // be placed after an interrupted reload.
            activeTurn = history.turnRunning ? history.turnFacts.starts.keys.max() : nil
            activeStep = nil
            activeTurnStartedAt = activeTurn.flatMap { history.turnFacts.starts[$0] }
            startPump(harness: harness, sessionID: session.id, after: history.after)
            Task { await self.refreshAccessModes() }
            Task { await self.refreshNativeMetrics() }
            Task { await self.refreshTrajectory() }
            Task { await self.loadCommands() }
            statusLine = "Session \(session.id.prefix(8)) open — type a task"
            appendStatus("Session \(resumedSession ? "resumed" : "created"): \(session.id); egress hosts=\(egressHosts.count)")
        } catch {
            reportError("会话打开失败：\(Self.condensed(String(describing: error)))")
        }
        refreshFiles()
        // Actions requested while the engine was recovering are applied once
        // the session is actually open.
        scheduleRecoveryQueueFlush()
    }

    /// Apply the selected provider's model and reasoning effort to the DSH
    /// session. The endpoint/base URL is host configuration, but DSH still
    /// needs the session-local model route: without this call it keeps the
    /// profile default and the user's provider model/effort would be inert.
    private func selectProviderModel(_ profile: ProviderProfile,
                                     sessionID: String,
                                     transport: any DSHRemoteTransport) async throws {
        var request: [String: JSONValue] = [
            "sessionId": .string(sessionID),
            // llm-deepseek registers this route; DEEPSEEK_BASE_URL selects
            // the endpoint and the host CredentialProvider supplies its key.
            "provider": .string("deepseek-official"),
            "model": .string(profile.model),
        ]
        if let effort = profile.reasoningEffort, !effort.isEmpty {
            request["reasoningEffort"] = .string(effort)
        }
        _ = try await transport.call("session/selectModel",
                                     args: .object(["request": .object(request)]))
    }

    /// Opens a new session through DSH and makes it the active chat.
    func newSession() async {
        await openManagedSession(id: nil)
    }

    @discardableResult
    func newSession(preset: String) async -> Bool {
        await openManagedSession(id: nil, preset: preset)
    }

    /// Resumes an existing DSH session by its server-issued identifier.
    func selectSession(_ id: String, switchGeneration: Int? = nil) async {
        let requested = id.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !requested.isEmpty else { reportError("会话 ID 不能为空"); return }
        await openManagedSession(id: requested, switchGeneration: switchGeneration)
    }

    @discardableResult
    private func openManagedSession(id: String?,
                                    preset: String? = nil,
                                    switchGeneration: Int? = nil) async -> Bool {
        // A person asking for another session supersedes any automatic reload;
        // the pending reload must not land after this switch. The switch token
        // is checked after every await inside `openAndActivateSession`, so an
        // older optimistic open cannot land after a newer tap either.
        cancelSessionReload()
        let isStillWanted: () -> Bool = { [weak self] in
            guard let self else { return false }
            guard let switchGeneration else { return true }
            return self.isSessionSwitchCurrent(switchGeneration)
        }
        if pcRuntime == nil, let id, DeviceSessionCoordinator.shared.isDeviceSession(id) {
            reportError("设备会话只能以只读监视方式打开")
            return false
        }
        if pcRuntime != nil {
            // The PC has no local Worker to park/resume/rebuild: the relay
            // connection is the only gate. The phone's recovery wait and D24
            // backoff never apply to it.
            //
            // Without a connection a session this phone cached is still
            // readable: paint it as a preview and say nothing (sending stays
            // refused by `cachedPreview`). Only a session with no cache is an
            // error, and then the copy names the real state.
            guard isStarted else {
                if let id, id != sessionID, showCachedPreview(for: id) {
                    return false
                }
                reportError(pcRuntime?.connection() == .connecting
                    ? "正在连接电脑，请稍候再打开会话"
                    : "电脑离线，无法打开会话")
                return false
            }
        } else {
            // W1-B: viewing a session never waits for the engine. A switch that
            // cannot activate right now (engine stopped/starting, a turn is
            // running, a lifecycle transition) paints the read-only projection
            // instead of refusing. The engine wins later when it answers.
            var canActivateNow = host != nil && !busy && !hostLifecycleTransition
                && !turnRunning && !keepingAlive
                && pendingQuestion == nil && pendingPermission == nil
                && !parked && !isReloadingSession
            // 新会话 has no materialized copy to view, so a stopped engine is
            // booted here. Session switches never take this path.
            if id == nil, !canActivateNow, host == nil, !busy {
                await start(autoRecover: true)
                canActivateNow = host != nil && !busy && !hostLifecycleTransition
                    && !turnRunning && !keepingAlive
                    && pendingQuestion == nil && pendingPermission == nil
                    && !parked && !isReloadingSession
            }
            if !canActivateNow {
                if let id {
                    // Returning to the engine's own session restores the rows
                    // that kept running behind the projection instead of
                    // painting a stale copy over them.
                    if id == sessionID, projectedRestore != nil {
                        discardProjectedView()
                        Task { await self.reloadActiveSessionRows() }
                        return true
                    }
                    // Tapping the session already on screen is not a reason to
                    // replace live rows with the (possibly older) projection.
                    if id == currentSessionID { return true }
                    if await viewProjectedSession(id: id, isStillWanted: isStillWanted) {
                        return true
                    }
                    if id != sessionID, id != cachedPreview.previewSessionID {
                        discardProjectedView()
                        if showCachedPreview(for: id,
                                             statusLine: "显示上次对话，正在同步…") {
                            return true
                        }
                    }
                    if host == nil, !isStartingEngine {
                        // Nothing materialized and no cache: only the engine can
                        // produce this session. Start it once and let the normal
                        // adoption path open the remembered session.
                        Task { await self.start(autoRecover: true) }
                    }
                    return false
                }
                // A brand-new session still needs the engine; the drawer's
                // 新会话 policy keeps this row disabled while busy.
                return false
            }
        }
        guard !busy else { return false }
        guard !hostLifecycleTransition else {
            reportError("引擎正在暂停或恢复，请稍候再切换会话")
            return false
        }
        guard !turnRunning && !keepingAlive && pendingQuestion == nil && pendingPermission == nil else {
            reportError("请先等待当前回合结束并处理待确认请求，再切换会话")
            return false
        }
        busy = true
        defer { busy = false }
        do {
            let harness: any AgentHarness
            if let activeHarness = self.harness {
                harness = activeHarness
            } else {
                harness = try await workspaceBackend.harness()
                self.harness = harness
            }
            let applied = try await openAndActivateSession(
                id: id, preset: preset, harness: harness, isStillWanted: isStillWanted)
            guard applied else {
                discardCachedPreview()
                discardProjectedView()
                return false
            }
            guard isStillWanted() else {
                discardCachedPreview()
                discardProjectedView()
                return false
            }
            appendStatus("Session \(id == nil ? "created" : "resumed"): \(sessionID ?? "")")
            return true
        } catch is CancellationError {
            discardCachedPreview()
            discardProjectedView()
            return false
        } catch {
            discardCachedPreview()
            discardProjectedView()
            reportError("无法\(id == nil ? "创建" : "恢复")会话：\(Self.condensed(String(describing: error)))")
            return false
        }
    }

    /// Paints the newest materialized page of `id` without touching the engine.
    /// This is the W1-A read-only projection (wal.md §11): it may lag the open
    /// epoch, so it is display-only and never becomes a send/durability input.
    @discardableResult
    private func viewProjectedSession(id: String,
                                      isStillWanted: () -> Bool) async -> Bool {
        guard isStillWanted() else { return false }
        let root = materializedHome.appendingPathComponent("sessions", isDirectory: true)
        let page = await Task.detached(priority: .userInitiated) {
            SessionProjectionReader(sessionsRoot: root).latestPage(sessionID: id)
        }.value
        guard let page, isStillWanted() else { return false }
        if viewedSessionID == nil {
            projectedRestore = ProjectedRestore(
                rows: items, statusLine: statusLine,
                transcriptReady: transcriptReady,
                showingCachedTranscript: isShowingCachedTranscript,
                hasMore: transcriptHasMore,
                beforeSeq: transcriptBeforeSeq, throughSeq: transcriptThroughSeq)
        }
        flushStreamingText()
        viewedSessionID = id
        isShowingProjectedTranscript = true
        items = page.items
        transcriptReady = true
        transcriptHasMore = page.hasMore
        transcriptBeforeSeq = page.beforeSeq
        transcriptThroughSeq = page.throughSeq
        transcriptError = nil
        isShowingCachedTranscript = false
        clearError()
        syncIdleTimer()
        if host != nil {
            Task { await self.alignProjectedSession(id) }
        }
        return true
    }

    /// Once the engine is ready the existing `session/list` + `session/page`
    /// RPCs are the authority for a viewed session too. This only replaces the
    /// visible rows; the engine's active session and turn state stay untouched.
    private func alignProjectedSession(_ id: String) async {
        guard viewedSessionID == id, host != nil else { return }
        do {
            let transport = try await transportForManagement()
            let history = try await loadSessionHistory(sessionID: id,
                                                       transport: transport)
            guard viewedSessionID == id else { return }
            flushStreamingText()
            items = NativeTranscriptProjector.restoring(
                history.items, preservingInputsFrom: items,
                inputReceipts: history.inputReceipts)
            transcriptHasMore = history.hasMore
            transcriptBeforeSeq = history.beforeSeq
            transcriptThroughSeq = history.throughSeq
            transcriptError = nil
            isShowingCachedTranscript = false
        } catch {
            // The projection stays readable; a later open/switch retries.
        }
    }

    /// Refreshes the engine-active transcript after the person comes back from
    /// a projection. Rows only: the engine already owns the turn facts.
    private func reloadActiveSessionRows() async {
        guard viewedSessionID == nil, let sessionID, host != nil else { return }
        do {
            let transport = try await transportForManagement()
            let history = try await loadSessionHistory(sessionID: sessionID,
                                                       transport: transport)
            guard viewedSessionID == nil, self.sessionID == sessionID else { return }
            flushStreamingText()
            items = NativeTranscriptProjector.restoring(
                history.items, preservingInputsFrom: items,
                inputReceipts: history.inputReceipts)
            transcriptHasMore = history.hasMore
            transcriptBeforeSeq = history.beforeSeq
            transcriptThroughSeq = history.throughSeq
            transcriptReady = true
            transcriptError = nil
            isShowingCachedTranscript = false
        } catch {
            // The restored rows stay readable; the next event or open retries.
        }
    }

    /// Leaves the projection because a live read for the same session landed.
    private func endProjectedView() {
        guard viewedSessionID != nil else { return }
        viewedSessionID = nil
        isShowingProjectedTranscript = false
        projectedRestore = nil
    }

    /// The switch did not land and the page must go back to what it showed.
    private func discardProjectedView() {
        guard let restore = projectedRestore else {
            endProjectedView()
            return
        }
        flushStreamingText()
        items = restore.rows
        statusLine = restore.statusLine
        transcriptReady = restore.transcriptReady
        isShowingCachedTranscript = restore.showingCachedTranscript
        transcriptHasMore = restore.hasMore
        transcriptBeforeSeq = restore.beforeSeq
        transcriptThroughSeq = restore.throughSeq
        viewedSessionID = nil
        isShowingProjectedTranscript = false
        projectedRestore = nil
    }

    /// Lists the materialized session copies off-main. Used by the management
    /// model while the engine is not running; the engine list replaces it on
    /// the next successful `session/list`.
    func projectedSessions() async -> [SessionProjectionSummary] {
        guard pcRuntime == nil else { return [] }
        let root = materializedHome.appendingPathComponent("sessions", isDirectory: true)
        return await Task.detached(priority: .userInitiated) {
            SessionProjectionReader(sessionsRoot: root).listSessions()
        }.value
    }

    /// Shared body of a user session switch and the automatic reload: opens
    /// `id`, re-applies the provider model, loads the durable history and only
    /// then replaces the visible transcript and starts the pump. Keeping the
    /// history behind the current `items` is what lets a reload leave the
    /// cached transcript on screen instead of blanking it first.
    ///
    /// `isStillWanted` is checked after every await, so a park or a session
    /// change abandons the work without mutating the page or reporting an error.
    @discardableResult
    private func openAndActivateSession(id: String?,
                                        preset: String?,
                                        expectedSessionID: String? = nil,
                                        harness: any AgentHarness,
                                        isStillWanted: () -> Bool) async throws -> Bool {
        try Task.checkCancellation()
        guard isStillWanted() else { return false }
        // A switch to a session this phone already has on disk paints that tail
        // before the network round trip. `session/open` + `session/page` still
        // replace it in one transaction when they land, and
        // `isShowingCachedTranscript` keeps the cache from being re-persisted.
        if let id, id != sessionID {
            beginCachedPreview(for: id, statusLine: "显示上次对话，正在同步…")
        }
        let session = try await harness.openSession(HarnessSessionRequest(
            sessionID: id, preset: preset,
            workspace: pcRuntime == nil ? "/dsh/workspace" : nil))
        try Task.checkCancellation()
        guard isStillWanted() else { return false }
        if let expectedSessionID,
           ChatSessionReload.shouldAbandonReload(initiatingSessionID: expectedSessionID,
                                                 currentSessionID: session.id) {
            return false
        }
        let transport = try await transportForManagement()
        try Task.checkCancellation()
        guard isStillWanted() else { return false }
        if pcRuntime == nil,
           let profile = try? PhoneModelProviderSettings.shared.load().selected {
            do {
                // Selecting the model is retried here: after a Worker restart
                // the first choice can fail (error 12), and this is the path
                // that re-runs it once the engine is back.
                try await selectProviderModel(profile, sessionID: session.id, transport: transport)
            } catch {
                appendStatus("The provider model could not be selected for this session: \(NativeLogRedaction.localizedError(error))")
            }
        }
        try Task.checkCancellation()
        guard isStillWanted() else { return false }
        // Load the chrome that decides the composer/dock heights beside the
        // history and apply it in the same update as `items`. Letting the
        // post-switch refresh tasks fill these one at a time is what moved the
        // stats line and the todo/plan docks after the drawer had closed.
        async let projectionsCall = loadProjectionValues(sessionID: session.id, transport: transport)
        async let goalCall = loadSessionGoal(sessionID: session.id, harness: harness)
        let history = try await loadSessionHistory(sessionID: session.id, transport: transport)
        let projectionValues = await projectionsCall
        let goal = await goalCall
        let projectionSnapshot = await Task.detached(priority: .userInitiated) {
            Self.projectionSnapshot(projectionValues)
        }.value
        try Task.checkCancellation()
        guard isStillWanted() else { return false }
        pumpTask?.cancel()
        // A queued snapshot for the previous session must not land after this
        // switch. The writer's sequence check drops it; in-flight work fails
        // the epoch check before it touches the file.
        TranscriptSnapshotWriter.shared.invalidate()
        resetSessionLedgers()
        endProjectedView()
        self.sessionID = session.id
        WorkspaceStorage.setCurrentSessionID(session.id, for: backendID)
        lastSeq = history.after
        flushStreamingText()
        streamDraftTracker.clearAll()
        // One transaction: the new history, stats, todos, plan and goal all
        // replace the old session before SwiftUI renders the page.
        items = history.items
        applyProjectionSnapshot(projectionSnapshot)
        self.goal = goal
        turnStartTimes = history.turnFacts.starts
        turnEndReasons = history.turnFacts.endReasons
        turnEndTimes = history.turnFacts.ends
        isShowingCachedTranscript = false
        // The live read replaced the preview; sending is allowed again.
        endCachedPreview()
        persistTranscriptSnapshot()
        transcriptHasMore = history.hasMore
        transcriptBeforeSeq = history.beforeSeq
        transcriptThroughSeq = history.throughSeq
        transcriptReady = true
        pendingPermission = nil
        pendingQuestion = nil
        turnRunning = history.turnRunning
        activeTurn = history.turnRunning ? history.turnFacts.starts.keys.max() : nil
        activeStep = nil
        activeTurnStartedAt = activeTurn.flatMap { history.turnFacts.starts[$0] }
        startPump(harness: harness, sessionID: session.id, after: history.after)
        Task { await self.refreshAccessModes() }
        Task { await self.refreshNativeMetrics() }
        Task { await self.refreshTrajectory() }
        Task { await self.loadCommands() }
        statusLine = "Session \(session.id.prefix(8)) open — type a task"
        clearError()
        return true
    }

    // MARK: Automatic session reload after a recovery

    /// Starts the single automatic re-open for a session that is open but has
    /// no transcript. Ignored when one is already scheduled or when the
    /// lifecycle is not idle. `requireForeground` is the adoption-failure rule:
    /// a retry is only queued while the person has the App in front.
    private func scheduleSessionReload(reason: String,
                                       delay: TimeInterval = 0,
                                       requireForeground: Bool = false) {
        guard sessionReloadTask == nil,
              let expectedSessionID = sessionID,
              ChatSessionReload.needsReloadAfterResume(
                  sessionID: expectedSessionID,
                  transcriptReady: transcriptReady,
                  parked: parked,
                  hostLifecycleTransition: hostLifecycleTransition)
        else { return }
        if requireForeground, UIApplication.shared.applicationState != .active { return }
        sessionReloadToken &+= 1
        let token = sessionReloadToken
        isReloadingSession = true
        appendStatus("Scheduling session reload (\(reason)); transcriptReady=false")
        sessionReloadTask = Task { @MainActor [weak self] in
            await self?.runSessionReload(reason: reason,
                                         expectedSessionID: expectedSessionID,
                                         token: token,
                                         delay: delay)
        }
    }

    /// Runs the automatic reload and its bounded retries. Every failure keeps
    /// the current error on screen; success is the normal open state.
    private func runSessionReload(reason: String,
                                  expectedSessionID: String,
                                  token: Int,
                                  delay: TimeInterval) async {
        defer { finishSessionReload(token: token) }
        var retriesUsed = 0
        var wait = delay
        while true {
            if wait > 0 {
                do { try await Task.sleep(for: .seconds(wait)) } catch { return }
            }
            wait = 0
            guard await waitForSessionReloadSlot(token: token,
                                                 expectedSessionID: expectedSessionID)
            else { return }
            do {
                try await performSessionReload(expectedSessionID: expectedSessionID,
                                               token: token,
                                               reason: reason)
                return
            } catch is CancellationError {
                return
            } catch {
                guard isReloadCurrent(token: token, expectedSessionID: expectedSessionID) else {
                    return
                }
                appendStatus("Session reload failed: \(NativeLogRedaction.error(error))")
                if let existing = userFacingError {
                    // Keep the failure that stranded the session; the person
                    // still needs that text if the retries do not recover it.
                    statusLine = existing
                } else {
                    reportError("无法重新加载会话：\(Self.condensed(String(describing: error)))")
                }
                guard ChatSessionReload.canRetryAfterFailure(
                    retriesUsed: retriesUsed,
                    appIsActive: UIApplication.shared.applicationState == .active,
                    sessionID: sessionID,
                    transcriptReady: transcriptReady,
                    parked: parked,
                    hostLifecycleTransition: hostLifecycleTransition)
                else { return }
                retriesUsed += 1
                wait = ChatSessionReload.retryDelay
                appendStatus("Session reload retry \(retriesUsed)/\(ChatSessionReload.maximumAutomaticRetries) in \(wait) s")
            }
        }
    }

    /// Re-opens the session captured by the trigger through the same path as a
    /// manual switch. The cached transcript stays on screen until the durable
    /// history has loaded.
    private func performSessionReload(expectedSessionID: String,
                                      token: Int,
                                      reason: String) async throws {
        guard isReloadCurrent(token: token, expectedSessionID: expectedSessionID) else {
            throw CancellationError()
        }
        let harness: any AgentHarness
        if let existing = self.harness {
            harness = existing
        } else if let host {
            harness = try await host.harness()
            self.harness = harness
        } else {
            throw CancellationError()
        }
        guard isReloadCurrent(token: token, expectedSessionID: expectedSessionID) else {
            throw CancellationError()
        }
        // Keep whatever `restoreCachedTranscriptIfAvailable` painted.
        restoreCachedTranscriptIfAvailable()
        statusLine = "正在重新加载会话…"
        appendStatus("Reloading session \(expectedSessionID.prefix(8)) (\(reason))…")
        let applied = try await openAndActivateSession(
            id: expectedSessionID,
            preset: nil,
            expectedSessionID: expectedSessionID,
            harness: harness,
            isStillWanted: { [weak self] in
                self?.isReloadCurrent(token: token,
                                      expectedSessionID: expectedSessionID) ?? false
            })
        guard applied else { throw CancellationError() }
        appendStatus("Session \(expectedSessionID.prefix(8)) reloaded; history and event pump restored")
    }

    /// Waits briefly for another start/switch to release `busy`; the reload
    /// never runs on top of one. Re-evaluates the captured session each tick.
    private func waitForSessionReloadSlot(token: Int,
                                          expectedSessionID: String) async -> Bool {
        let deadline = Date().addingTimeInterval(5)
        while busy, Date() < deadline {
            guard isReloadCurrent(token: token, expectedSessionID: expectedSessionID) else {
                return false
            }
            do { try await Task.sleep(for: .milliseconds(100)) } catch { return false }
        }
        return !busy && isReloadCurrent(token: token, expectedSessionID: expectedSessionID)
    }

    /// The captured session is still the current one and is still missing its
    /// transcript. A park or session change makes this false.
    private func isReloadCurrent(token: Int, expectedSessionID: String) -> Bool {
        sessionReloadToken == token
            && isReloadingSession
            && !Task.isCancelled
            && host != nil
            && !ChatSessionReload.shouldAbandonReload(initiatingSessionID: expectedSessionID,
                                                      currentSessionID: sessionID)
            && ChatSessionReload.needsReloadAfterResume(sessionID: sessionID,
                                                        transcriptReady: transcriptReady,
                                                        parked: parked,
                                                        hostLifecycleTransition: hostLifecycleTransition)
    }

    private func finishSessionReload(token: Int) {
        guard sessionReloadToken == token else { return }
        sessionReloadTask = nil
        isReloadingSession = false
    }

    /// Cancels a scheduled or running reload. The token bump makes any await
    /// already inside `openAndActivateSession` stop before it can touch state.
    private func cancelSessionReload() {
        guard sessionReloadTask != nil || isReloadingSession else { return }
        sessionReloadToken &+= 1
        sessionReloadTask?.cancel()
        sessionReloadTask = nil
        isReloadingSession = false
    }

    /// Applies a saved model-service change to the running host.
    ///
    /// The host captures its credential provider when it boots, so a key added
    /// while it runs is invisible to the gateway: every model request then
    /// fails with the provider's 401 and the app can only say "密钥不被接受".
    /// Restarting re-reads the provider document and rebinds the key.
    func reloadModelProvider() async {
        guard isStarted, !hostLifecycleTransition else {
            appendStatus("模型服务已保存；引擎下次启动时生效")
            return
        }
        guard !turnRunning else {
            appendStatus("模型服务已保存；当前回合结束后重启引擎生效")
            return
        }
        let previousSession = sessionID
        await stop()
        await start()
        if let previousSession, sessionID != previousSession {
            await selectSession(previousSession)
        }
        appendStatus("模型服务已保存，引擎已重启")
    }

    /// 归档的正好是当前打开的那个会话:把它从页面上摘掉,回到空屏,
    /// 不让用户停在一个已经不在列表里的对话上。不关宿主、不动别的会话。
    func detachArchivedSession() async {
        cancelSessionReload()
        pendingSessionSwitch = nil
        isSessionSwitchWorkStarted = false
        pumpTask?.cancel(); pumpTask = nil
        eventStreamRecovering = false
        let archivedSessionID = sessionID
        if let harness, let sessionID { await harness.closeSession(sessionID) }
        TranscriptSnapshotWriter.shared.invalidate()
        // The archived session is removed from the page. Its visual tail stays
        // in the transcript cache, but an interrupted-stream draft belongs to
        // the live turn that is no longer on screen.
        streamDraftTracker.clearAll()
        if let archivedSessionID {
            NativeStreamDraftStore.shared.delete(backend: backendID,
                                                 sessionID: archivedSessionID)
        }
        harness = nil
        sessionID = nil
        transcriptReady = false
        resourceMeter.endTurn()
        flushStreamingText()
        items = []
        pendingPermission = nil
        pendingQuestion = nil
        turnRunning = false
        startedAt = nil
    }

    func stop() async {
        cancelBackoffRetry()
        cancelSessionReload()
        pendingSessionSwitch = nil
        isSessionSwitchWorkStarted = false
        // A stop closes the session; keep the already-visible partial text for
        // the next launch instead of losing the last throttle window.
        flushStreamingText()
        flushStreamDraft(immediately: true)
        if pcRuntime != nil {
            guard !busy else { return }
            busy = true
            defer { busy = false }
            pumpTask?.cancel(); pumpTask = nil
            eventStreamRecovering = false
            if let harness, let sessionID { await harness.closeSession(sessionID) }
            harness = nil; sessionID = nil
            transcriptReady = false
            pendingPermission = nil; pendingQuestion = nil
            availableAccessModes = []; currentAccessMode = nil; accessModeError = nil; accessModeLoading = false
            turnRunning = false
            statusLine = "电脑会话已关闭"
            return
        }
        // An explicit stop always pauses queued preparation first, including a
        // boot that queued work started: that boot must not drain afterwards.
        explicitStopRevision &+= 1
        queuedPreparationPaused = true
        recoveryFlushTask?.cancel()
        startDeferredUntilEligible = false
        guard !busy && !hostLifecycleTransition else {
            reportError("引擎操作尚未完成，排队消息已暂停；请稍候再停止")
            return
        }
        guard let host else {
            stopBotTurnPolling()
            await botLaunch?.composition.stop()
            if let composition = botLaunch?.composition {
                botRuntimeState = composition.state
            }
            return
        }
        busy = true
        defer { busy = false }
        pumpTask?.cancel(); pumpTask = nil
        eventStreamRecovering = false
        if let harness, let sessionID { await harness.closeSession(sessionID) }
        harness = nil; sessionID = nil
        transcriptReady = false
        pendingPermission = nil; pendingQuestion = nil
        availableAccessModes = []; currentAccessMode = nil; accessModeError = nil; accessModeLoading = false
        stopBotTurnPolling()
        await botLaunch?.composition.stop()
        if let composition = botLaunch?.composition {
            botRuntimeState = composition.state
        }
        do { try await host.stop() } catch { reportError("停止时报告错误：\(Self.condensed(String(describing: error)))") }
        anchor.shutdown()
        hostEventTask?.cancel(); hostEventTask = nil
        self.host = nil
        startedAt = nil
        turnRunning = false
        parked = false
        foregroundResumeRequested = false
        backgroundParkRequested = false
        hostLifecycleTransition = false
        syncIdleTimer()
        statusLine = "Host stopped"
        appendStatus("Host stopped")
    }

    private func resetSessionLedgers() {
        trajectoryRefreshTask?.cancel()
        trajectoryRefreshTask = nil
        nativeMetricsRefreshTask?.cancel()
        nativeMetricsRefreshTask = nil
        sessionStats = nil
        tokenUsage = nil
        contextPressure = nil
        contextBreakdown = nil
        projectionValues = nil
        goal = nil
        eventStreamRecovering = false
        activeTurn = nil
        activeStep = nil
        activeTurnStartedAt = nil
        turnStartTimes = [:]
        turnEndReasons = [:]
        turnEndTimes = [:]
        trajectoryEntries = []
        trajectoryHasMore = false
        trajectoryError = nil
        trajectoryThroughSeq = nil
        trajectoryBeforeSeq = nil
        transcriptHasMore = false
        transcriptError = nil
        transcriptThroughSeq = nil
        transcriptBeforeSeq = nil
        availableCommands = []
        commandsError = nil
        lastCommandExecution = nil
        availableAccessModes = []
        currentAccessMode = nil
        accessModeError = nil
        accessModeLoading = true
    }

    // MARK: Scene phase (D14 park / resume)

    /// Parks the host when the app leaves the foreground and resumes it when
    /// the app is active again. Without this the WKWebView Worker is simply
    /// frozen by iOS mid-turn and every connection it holds dies, so the next
    /// event after returning is an error. A park drains the work in flight
    /// (up to `drainDeadline`, 20 s here) and cancels what is still open; a
    /// resume replays the WAL and the same session continues.
    ///
    /// `PhoneDSHProbeApp` is the caller, through `ProbeScenePhaseForwarding`.
    /// A running turn with background keep-alive holds a silent playback
    /// session and leaves the host running. An idle host still parks.
    func scenePhaseChanged(_ phase: ScenePhase) async {
        if phase == .active {
            continuedTurnSuppressed = false
            syncContinuedTurn()
        }
        // Leaving the foreground is the last guaranteed main-actor window
        // before iOS may suspend or kill a streaming WebContent. Apply the
        // pending deltas and hand the current draft to the off-main writer now;
        // the submit itself performs no filesystem work.
        if NativeStreamDraftPolicy.shouldFlushOnScenePhase(active: phase == .active) {
            flushStreamingText()
            flushStreamDraft(immediately: true)
        }
        appIsActive = phase == .active
        transcriptGate.isForeground = isAppForeground
        BotPresenceCenter.shared.update(appActive: appIsActive)
        // The scene is the trigger that releases a parked history adoption:
        // this is the one commit, done before any further scene work can paint.
        if appIsActive { adoptDeferredTranscriptIfForeground() }
        // PC lifecycle is connection-only: nothing to park or keep alive. On
        // foreground return, nudge the relay client's reconnect loop. The
        // phone's resume/rebuild/keep-alive state machine below must never run
        // for it (there is no local Worker).
        if let pcRuntime {
            if phase == .active { await pcRuntime.client.foregroundResumed() }
            return
        }
        // Leaving the foreground drops a pending D24 retry; the person will
        // start the engine explicitly when they come back.
        if let host, phase == .active || phase == .background {
            // The App's real scene phase is the authority for resume
            // cancellation; the host's own platform observer only keeps the
            // background-boot gate truthful. `.inactive` is a transient
            // interruption (call/dialog/app switcher), so it must not cancel
            // a resume that is about to become active again.
            await host.setForeground(phase == .active)
        }
        if phase == .background {
            cancelBackoffRetry()
            // The host cancels the in-flight resume and releases its gate.
            // This timer would otherwise fire while the App is frozen and
            // rebuild an engine that is already back in a clean state.
            resumeWatchdogTask?.cancel()
            resumeWatchdogTask = nil
        }
        if phase == .active, outboxNeedsDrain { scheduleRecoveryQueueFlush() }
        if phase == .active, pcRuntime == nil { scheduleExternalAdmissionPass() }
        // A start refused while the App was ineligible (background without a
        // resident keep-alive) runs now; queued work joins it through the flush.
        if phase == .active, host == nil, startDeferredUntilEligible, !busy, pcRuntime == nil {
            startDeferredUntilEligible = false
            Task { @MainActor [weak self] in await self?.start(autoRecover: true) }
        }
        guard let host else { return }
        switch phase {
        case .background:
            // The next foreground return gets its own one automatic rebuild.
            resumeAutoRebuildsUsed = 0
            if hostLifecycleTransition {
                foregroundResumeRequested = false
                backgroundParkRequested = true
                return
            }
            guard !parked, !keepingAlive else { return }
            if continuedTurnRunning {
                appendStatus("App in background: the continued-processing task keeps the turn running (progress on the lock screen / Dynamic Island)")
                return
            }
            beginBackgroundTask()
            // A running turn is kept alive (the user's task continues), and so are
            // any Bot's running turn, a routine due inside the keep-alive window,
            // and an armed TonoLink wake word. Any other idle host is parked as
            // before, which costs no battery.
            let routineDueSoon = await botRuntime?.hasRoutineDueSoon() ?? false
            if backgroundKeepAlive
                && (turnRunning || botTurnsRunning || routineDueSoon
                    || TonoLinkVoiceHost.shared.isArmed) {
                do {
                    try beginKeepAlive()
                    appendStatus("App in background: keeping the agent alive with a silent audio session; the turn continues")
                    return
                } catch {
                    appendStatus("Keep-alive audio failed (\(error)); parking the host instead")
                }
            }
            await parkHost(host)
        case .active:
            // iOS may have reaped the Bot MCP listener while suspended. Heal it
            // before deciding whether this foreground return can continue the
            // existing Host.
            _ = await botListenerSupervisor?.foregroundBecameActive()
            if let supervisor = botListenerSupervisor,
               !supervisor.hostEndpointIsCurrent,
               !hostLifecycleTransition, !engineRebuildInProgress {
                appendStatus("Bot MCP listener recovered on a new port; rebuilding the engine so the Worker gets the new URL")
                await rebuildEngineForMCPListenerChange(previousHost: host)
                return
            }
            if keepingAlive {
                endKeepAlive()
                appendStatus("Back in the foreground; keep-alive audio stopped")
                endBackgroundTask()
                refreshFiles()
            }
            if hostLifecycleTransition {
                backgroundParkRequested = false
                foregroundResumeRequested = true
                appendStatus("Foreground return queued until the host pause completes")
                return
            }
            if !parked {
                if await host.diagnostics().hostState == .backoff {
                    await recoverLiveHostFromBackoffIfNeeded(host, reason: "foreground-active")
                }
                return
            }
            await resumeHost(host)
        case .inactive:
            break
        @unknown default:
            break
        }
    }

    /// Starts the silent-audio keep-alive and its background heartbeat. Shared
    /// by `scenePhaseChanged` and the backend lifecycle seam so `keepingAlive`
    /// and the heartbeat task are owned in one place.
    private func beginKeepAlive() throws {
        keepAlive.onEvent = { [weak self] message in self?.appendStatus(message) }
        try keepAlive.start()
        keepingAlive = true
        BotPresenceCenter.shared.update(keepingAlive: true)
        startBackgroundHeartbeat()
    }

    /// Stops the silent-audio keep-alive and heartbeat. The caller owns the
    /// user-facing status line and the background-task release.
    private func endKeepAlive() {
        guard keepingAlive else { return }
        stopBackgroundHeartbeat()
        keepAlive.stop()
        keepingAlive = false
        BotPresenceCenter.shared.update(keepingAlive: false)
    }

    /// A tool is about to open another app (Shortcuts) mid-turn. Arm the
    /// keep-alive audio now, while this app is still in the foreground: started
    /// from `didEnterBackground` it can be refused, and the fallback park then
    /// fails with "did not quiesce" because iOS has already frozen the Worker.
    func prepareForExternalAppHandoff() {
        guard backgroundKeepAlive, turnRunning, host != nil, !parked, !keepingAlive else { return }
        do {
            try beginKeepAlive()
            appendStatus("Opening another app mid-turn: keep-alive audio armed in the foreground")
        } catch {
            appendStatus("Keep-alive audio failed before the app switch (\(NativeLogRedaction.error(error)))")
        }
    }

    /// The open attempt finished. If the other app did not take the
    /// foreground, release the audio armed by `prepareForExternalAppHandoff`.
    func externalAppHandoffFinished(opened: Bool) {
        guard keepingAlive else { return }
        Task { [weak self] in
            // The scene usually reports `.background` shortly after `open`
            // returns; give it a moment before deciding nothing left.
            if opened { try? await Task.sleep(for: .seconds(3)) }
            guard let self, self.keepingAlive,
                  UIApplication.shared.applicationState == .active else { return }
            self.endKeepAlive()
            self.appendStatus("No app switch happened; keep-alive audio released")
        }
    }

    private func parkHost(_ host: PhoneDSHHost) async {
        // A park interrupts a reload cleanly; the resume trigger queues a new
        // one. The token bump stops a reload already awaiting the host.
        cancelSessionReload()
        guard !hostLifecycleTransition else { return }
        hostLifecycleTransition = true
        // Every early return, thrown error or lost continuation must release
        // the flag: while it is set the composer reads "处理中" and every
        // send/session switch/park/resume is refused. The watchdog is the
        // last resort behind the host's own 20 s drain bound.
        let watchdog = transitionWatchdog(seconds: 60, label: "Host park")
        defer {
            watchdog.cancel()
            hostLifecycleTransition = false
        }
        appendStatus("App in background: parking the host (in-flight work gets the drain window, then the turn is cancelled)…")
        // I5: project the earliest WakeDemand before the host parks, then
        // refresh the schedule mirror before the engine goes away.
        await EngineLaunchOrchestrator.shared.appDidEnterBackground()
        await refreshDshScheduleMirror()
        do {
            try await host.park()
            parked = true
            resourceMeter.endTurn()
            appendStatus("Host parked; resume by returning to the app")
        } catch {
            parked = false
            reportError("引擎暂停失败：\(error)")
        }
        endBackgroundTask()
        let shouldResume = foregroundResumeRequested
        foregroundResumeRequested = false
        let shouldParkAgain = backgroundParkRequested
        backgroundParkRequested = false
        // Release before the queued follow-up so it passes its own guard.
        hostLifecycleTransition = false
        if shouldResume && parked {
            await resumeHost(host)
        } else if !parked,
                  shouldResume || UIApplication.shared.applicationState == .active,
                  await host.diagnostics().hostState == .backoff {
            await recoverLiveHostFromBackoffIfNeeded(host, reason: "park-aborted-backoff")
        } else if shouldParkAgain && !parked {
            await parkHost(host)
        }
    }

    /// Resumes a parked host from the UI (the drawer opens sessions from any
    /// state). Returns once the resume attempt finished.
    func resumeParkedHost() async {
        guard let host, !hostLifecycleTransition else { return }
        if parked {
            await resumeHost(host)
        } else if await host.diagnostics().hostState == .backoff {
            await recoverLiveHostFromBackoffIfNeeded(host, reason: "manual-resume")
        }
    }

    private func recoverLiveHostFromBackoffIfNeeded(_ host: PhoneDSHHost,
                                                    reason: String) async {
        guard self.host === host,
              executionEligible,
              !hostLifecycleTransition,
              !engineRebuildInProgress,
              !busy else { return }
        let diag = await host.diagnostics()
        guard diag.hostState == .backoff else { return }

        hostLifecycleTransition = true
        var pendingDeadline: Date?
        var shouldRebuild = false
        var recovered = false
        do {
            try await host.resume()
            recovered = true
        } catch let phoneError as PhoneDSHError {
            if case .backoffNotElapsed(let deadline) = phoneError {
                pendingDeadline = deadline
            } else {
                Self.appendDiagnostic("live-host backoff recovery failed (\(reason)): \(NativeLogRedaction.error(phoneError))")
                shouldRebuild = true
            }
        } catch {
            Self.appendDiagnostic("live-host backoff recovery failed (\(reason)): \(NativeLogRedaction.error(error))")
            shouldRebuild = true
        }
        hostLifecycleTransition = false

        if recovered {
            parked = false
            backoffRetryAttempts = 0
            removeBackoffDemand()
            userFacingError = nil
            engineIncarnation &+= 1
            announceEngineIncarnation()
            appendStatus("Host recovered from backoff (\(reason)); the session continues from the WAL")
            refreshFiles()
            await reconcileTurnStateAfterResume()
            if eventStreamRecovering, pcRuntime == nil, let harness, let sessionID {
                appendStatus("Event stream restarted after backoff recovery")
                startPump(harness: harness, sessionID: sessionID, after: lastSeq)
            }
            scheduleRecoveryQueueFlush()
            return
        }

        if let deadline = pendingDeadline {
            scheduleLiveHostBackoffRetry(host, deadline: deadline, reason: reason)
            return
        }

        if shouldRebuild,
           !engineRebuildInProgress,
           ChatResumeRecovery.decision(afterResumeFailure: resumeAutoRebuildsUsed) == .rebuildEngine {
            resumeAutoRebuildsUsed += 1
            if !isSilentLaunch { resumeSlowNotice = true }
            await rebuildEngine(
                previousHost: host,
                status: ChatResumeRecovery.slowText,
                reason: "Live host backoff recovery failed (\(reason)); rebuilding the engine once")
        }
    }

    private func scheduleLiveHostBackoffRetry(_ host: PhoneDSHHost,
                                              deadline: Date,
                                              reason: String) {
        switch ChatBackoffRetry.decision(deadline: deadline,
                                         now: Date(),
                                         attempts: backoffRetryAttempts) {
        case .retry(let delay, let attempt):
            backoffRetryAttempts = attempt
            let dueAtMs = Int64(deadline.timeIntervalSince1970 * 1000)
            let seconds = max(1, Int(ceil(max(0, delay))))
            if !isSilentLaunch { statusLine = "引擎将在 \(seconds) 秒后自动恢复" }
            appendStatus("Live host backoff (\(reason)): auto-resume \(attempt)/\(ChatBackoffRetry.maximumAttempts) in \(String(format: "%.1f", delay)) s")
            backoffRetryTask?.cancel()
            let nanoseconds = UInt64(max(0, delay) * 1_000_000_000)
            backoffRetryTask = Task { @MainActor [weak self] in
                await EngineLaunchOrchestrator.shared.upsertWakeDemand(
                    WakeDemand(source: .hostRetry, key: "engineBoot",
                               dueAtMs: dueAtMs, kind: .once, userVisible: false))
                try? await Task.sleep(nanoseconds: nanoseconds)
                guard !Task.isCancelled, let self else { return }
                self.backoffRetryTask = nil
                guard self.host === host else { return }
                guard UIApplication.shared.applicationState == .active || self.executionEligible else { return }
                self.appendStatus("Live host backoff elapsed; calling resume()")
                await self.recoverLiveHostFromBackoffIfNeeded(host, reason: "backoff-deadline-elapsed")
            }
        case .waitForManualStart(let remaining):
            backoffRetryTask?.cancel(); backoffRetryTask = nil
            removeBackoffDemand()
            engineNeedsReset = true
            let seconds = max(1, Int(ceil(remaining)))
            if !isSilentLaunch { statusLine = "引擎将在 \(seconds) 秒后可恢复，请稍后手动启动" }
            appendStatus("Live host backoff deadline is far away; automatic resume disabled")
        case .exhausted(let attempts):
            backoffRetryTask?.cancel(); backoffRetryTask = nil
            removeBackoffDemand()
            engineNeedsReset = true
            reportError("引擎自动恢复 \(attempts) 次仍未成功，请点击「重新启动引擎」")
        }
    }

    private func resumeHost(_ host: PhoneDSHHost) async {
        guard executionEligible, !Task.isCancelled, parked, !hostLifecycleTransition else { return }
        hostLifecycleTransition = true
        // The Worker booted with the URL captured at Host construction. If the
        // listener had to move to a new port, resuming would just replay the
        // old, dead URL; rebuild instead so the next Worker receives the new
        // environment. A same-port rebind keeps the URL valid and resumes.
        if let supervisor = botListenerSupervisor {
            _ = await supervisor.willResumeHost()
            guard executionEligible, !Task.isCancelled else {
                hostLifecycleTransition = false
                return
            }
            if !supervisor.hostEndpointIsCurrent {
                hostLifecycleTransition = false
                appendStatus("Bot MCP listener recovered on a new port; rebuilding instead of resuming the old Worker URL")
                await rebuildEngineForMCPListenerChange(previousHost: host)
                return
            }
        }
        // `host.resume()` returns at once on a `.running` host. A host that is
        // running while this model parked it was booted behind the
        // orchestrator, and iOS may have killed that Worker in suspension: the
        // early return then left a dead channel that every call timed out on.
        // Rebuild instead of trusting it.
        if await host.state == .running {
            hostLifecycleTransition = false
            parked = false
            await rebuildEngine(previousHost: host, status: ChatResumeRecovery.slowText,
                                reason: "Host was running while parked (booted outside the launch orchestrator); rebuilding instead of resuming")
            return
        }
        beginResumeRecoveryObservation()
        // The host owns the short resume budgets. This watchdog is only the
        // last resort behind them; when it fires it starts the same automatic
        // rebuild instead of merely releasing the flag.
        let watchdog = resumeWatchdog(host: host)
        resumeWatchdogTask = watchdog
        var didResume = false
        var rebuildNeeded = false
        var resumeWasCancelled = false
        do {
            try await host.resume()
            parked = false
            didResume = true
            guard executionEligible else {
                watchdog.cancel()
                resumeWatchdogTask = nil
                hostLifecycleTransition = false
                foregroundResumeRequested = false
                backgroundParkRequested = false
                endResumeRecoveryObservation()
                await parkForWakeDeadline()
                return
            }
            // A resume is a new adopted incarnation for the sweep merge key
            // (§10.2.5) and owes one ReadySweep (I4).
            engineIncarnation &+= 1
            announceEngineIncarnation()
            Task { @MainActor [weak self] in await self?.refreshDshScheduleMirror() }
            appendStatus("Host resumed; the session continues from the WAL")
            refreshFiles()
            await reconcileTurnStateAfterResume()
            // A pump that failed while parked can be blocked in a resync issued
            // against the parked page and never return. Restart it from the last
            // delivered seq on the resumed host so this session's events arrive
            // (a background resume has no foreground reload to repair it).
            if eventStreamRecovering, pcRuntime == nil, let harness, let sessionID {
                appendStatus("Event stream restarted after resume")
                startPump(harness: harness, sessionID: sessionID, after: lastSeq)
            }
        } catch {
            if Self.isResumeCancelled(error) {
                // The App went to the background. The host released its gate
                // and tore down the half-booted page; stay parked so the next
                // active phase starts a fresh resume instead of rebuilding.
                resumeWasCancelled = true
                parked = true
                resumeSlowNotice = false
                appendStatus("App left the foreground; the resume was cancelled and will restart on return")
            } else {
                appendStatus("Host resume failed: \(NativeLogRedaction.error(error))")
                if !engineRebuildInProgress {
                    switch ChatResumeRecovery.decision(
                        afterResumeFailure: resumeAutoRebuildsUsed) {
                    case .rebuildEngine:
                        resumeAutoRebuildsUsed += 1
                        if !isSilentLaunch { resumeSlowNotice = true }
                        rebuildNeeded = true
                    case .offerManualRestart:
                        reportEngineRecoveryFailure()
                    }
                }
            }
        }
        watchdog.cancel()
        resumeWatchdogTask = nil
        let shouldPark = backgroundParkRequested
        let shouldRetry = resumeWasCancelled && foregroundResumeRequested && appIsActive
        foregroundResumeRequested = false
        backgroundParkRequested = false
        // Release before the queued follow-up so it passes its own guard.
        hostLifecycleTransition = false
        if rebuildNeeded {
            await rebuildEngineAfterResumeFailure(previousHost: host)
        } else {
            endResumeRecoveryObservation()
        }
        if shouldPark && !parked && !engineRebuildInProgress {
            await parkHost(host)
        } else if shouldRetry {
            await resumeHost(host)
        } else if didResume {
            // The history load may have died while the host was parking; the
            // resume is now the point where that session can be re-opened.
            scheduleSessionReload(reason: "host resumed without a transcript",
                                  requireForeground: true)
            scheduleRecoveryQueueFlush()
        }
    }

    /// The old 300 s watchdog only cleared `hostLifecycleTransition`, which left
    /// an unusable App. This one starts the one automatic rebuild when the
    /// host's own resume bounds failed to return.
    private static func isResumeCancelled(_ error: Error) -> Bool {
        if let error = error as? PhoneDSHError, case .resumeCancelled = error {
            return true
        }
        return false
    }

    private func resumeWatchdog(host: PhoneDSHHost) -> Task<Void, Never> {
        let seconds = max(1, Int(ceil(hostResumeWatchdogTimeout)))
        return Task { @MainActor [weak self] in
            try? await Task.sleep(nanoseconds: UInt64(seconds) * 1_000_000_000)
            guard !Task.isCancelled, let self, self.hostLifecycleTransition else { return }
            self.appendStatus("Host resume watchdog expired; starting the automatic rebuild")
            self.hostLifecycleTransition = false
            guard self.resumeAutoRebuildsUsed
                    < ChatResumeRecovery.maximumAutomaticRebuilds else {
                self.reportEngineRecoveryFailure()
                return
            }
            self.resumeAutoRebuildsUsed += 1
            if !self.isSilentLaunch { self.resumeSlowNotice = true }
            await self.rebuildEngineAfterResumeFailure(previousHost: host)
        }
    }

    private func beginResumeRecoveryObservation() {
        resumeSlowTask?.cancel()
        resumeSlowNotice = false
        resumeSlowTask = Task { @MainActor [weak self] in
            try? await Task.sleep(
                for: .milliseconds(Int(ChatResumeRecovery.slowThreshold * 1_000)))
            guard !Task.isCancelled, let self, self.isHostRecovering else { return }
            if !self.isSilentLaunch { self.resumeSlowNotice = true }
        }
    }

    private func endResumeRecoveryObservation() {
        resumeSlowTask?.cancel()
        resumeSlowTask = nil
        resumeSlowNotice = false
    }

    private func reportEngineRecoveryFailure() {
        resumeSlowNotice = false
        engineNeedsReset = true
        reportError(ChatResumeRecovery.manualRestartText)
    }

    /// One full engine rebuild after a failed resume: stop the old host, drop
    /// its WKWebView, cold-boot `start()` and re-open the session the person was
    /// looking at. The old host's `stop()` is retried briefly because a watchdog
    /// may fire while the host is still finishing its own resume teardown.
    private func rebuildEngineAfterResumeFailure(previousHost: PhoneDSHHost) async {
        await rebuildEngine(previousHost: previousHost,
                            status: ChatResumeRecovery.slowText,
                            reason: "Resume did not finish; rebuilding the engine once")
    }

    /// A listener rebind that changed the port invalidates the URL the current
    /// Host captured for its Worker. Cold-boot a replacement instead of
    /// resuming or retrying an incarnation that can only reach a dead port.
    private func rebuildEngineForMCPListenerChange(previousHost: PhoneDSHHost) async {
        await rebuildEngine(previousHost: previousHost,
                            status: "重启引擎…",
                            reason: "Bot MCP listener recovered on a new port; rebuilding so the Worker gets the new URL")
    }

    private func rebuildEngine(previousHost: PhoneDSHHost,
                               status: String,
                               reason: String) async {
        guard !engineRebuildInProgress else { return }
        engineRebuildInProgress = true
        if !isSilentLaunch { resumeSlowNotice = true }
        let desiredSessionID = sessionID
        if !isSilentLaunch { statusLine = status }
        appendStatus(reason)
        defer { engineRebuildInProgress = false }
        var stopped = false
        var lastStopError: Error?
        for attempt in 0..<3 {
            do {
                try await previousHost.stop()
                stopped = true
                break
            } catch {
                lastStopError = error
                appendStatus("Engine rebuild is waiting for the host gate (attempt \(attempt + 1))")
                try? await Task.sleep(for: .milliseconds(750))
            }
        }
        guard stopped else {
            resumeSlowNotice = false
            engineNeedsReset = true
            let detail = Self.condensed(lastStopError.map { String(describing: $0) } ?? "unknown")
            let message = "引擎恢复失败：旧引擎未能停止（\(detail)）。"
                + "请点击「重新启动引擎」重试。"
            reportError(message)
            if host != nil, failedHost == nil {
                failedHost = host
                host = nil
            }
            return
        }
        // The host now shuts its engine down on every release path; the anchor
        // is the App's second owner and must drop the old view as well.
        anchor.shutdown()
        discardRuntimeForEngineRebuild()
        if let desiredSessionID {
            // P18: the phone singleton's remembered session lives in the
            // backend-scoped store, not the legacy bare UserDefaults key.
            WorkspaceStorage.setCurrentSessionID(desiredSessionID, for: .phone)
        }
        await start(autoRecover: false)
        if host == nil && backoffRetryTask == nil {
            reportEngineRecoveryFailure()
        }
        scheduleRecoveryQueueFlush()
    }

    /// Clears the App-side host state without reporting a normal stop; the
    /// wanted session stays in the P18 scoped current-session store so
    /// `start()`'s adoption re-opens it.
    private func discardRuntimeForEngineRebuild() {
        cancelSessionReload()
        pumpTask?.cancel(); pumpTask = nil
        eventStreamRecovering = false
        hostEventTask?.cancel(); hostEventTask = nil
        host = nil
        failedHost = nil
        engineNeedsReset = false
        harness = nil
        sessionID = nil
        transcriptReady = false
        pendingPermission = nil
        pendingQuestion = nil
        availableAccessModes = []
        currentAccessMode = nil
        accessModeError = nil
        accessModeLoading = false
        startedAt = nil
        turnRunning = false
        parked = false
        foregroundResumeRequested = false
        backgroundParkRequested = false
        if keepingAlive {
            stopBackgroundHeartbeat()
            keepAlive.stop()
            keepingAlive = false
            BotPresenceCenter.shared.update(keepingAlive: false)
            endBackgroundTask()
        }
        syncIdleTimer()
    }

    /// Delivers the durable outbox once the engine lifecycle is idle. Session
    /// switches are not drained here: their own worker waits on
    /// ``sessionSwitchGate`` and performs the latest optimistic target after the
    /// lifecycle settles, so there is exactly one pending switch structure.
    private func flushPendingRecoveryUIActions() async {
        guard !isHostRecovering, !busy, !engineNeedsReset, host != nil, queuedDeliveryEligible else {
            appendStatus("Queued delivery held before drain (recovering=\(isHostRecovering) busy=\(busy) reset=\(engineNeedsReset) host=\(host != nil) eligible=\(queuedDeliveryEligible))")
            if recoveryFlushTask == nil { scheduleRecoveryQueueFlush() }
            return
        }
        recoveryFlushRequested = false
        await drainSendOutbox()
    }

    private func scheduleRecoveryQueueFlush() {
        guard outboxNeedsDrain else { return }
        guard pcRuntime == nil else { return }
        if recoveryFlushTask != nil {
            recoveryFlushRequested = true
            return
        }
        recoveryFlushRequested = false
        // This single task joins all queued requests. Existing Host methods still
        // own boot/resume/exclusive transitions, and failed entries remain durable.
        recoveryFlushTask = Task { @MainActor [weak self] in
            guard let self else { return }
            defer {
                self.recoveryFlushTask = nil
                // A fresh send may arrive while a canceled preparation unwinds.
                if (Task.isCancelled || self.recoveryFlushRequested), !self.queuedPreparationPaused,
                   self.outboxNeedsDrain, self.queuedDeliveryEligible, !self.engineNeedsReset {
                    self.scheduleRecoveryQueueFlush()
                }
            }
            // One preparation per task: after start/resume the loop waits for the
            // engine to become ready instead of draining once mid-recovery (a
            // background resume has no later page event to retry the drain).
            var prepared = false
            for _ in 0..<300 {
                guard !Task.isCancelled, self.outboxNeedsDrain else { return }
                guard UIApplication.shared.isProtectedDataAvailable else {
                    self.appendStatus("Queued delivery saved; waiting for the phone to be unlocked")
                    return
                }
                let decision = ChatDeliveryPreparation.decide(
                    foreground: UIApplication.shared.applicationState != .background,
                    keepingAlive: self.keepingAlive,
                    hostPresent: self.host != nil, parked: self.parked,
                    transitioning: self.hostLifecycleTransition || self.engineRebuildInProgress,
                    busy: self.busy || self.backoffRetryTask != nil,
                    transportReady: self.harness != nil && self.sessionID != nil,
                    requiresRecovery: self.engineNeedsReset, userPaused: self.queuedPreparationPaused,
                    residentAudio: SilentAudioKeepAlive.shared.isActive,
                    leaseRemainingMs: self.activeWakeLease?.remainingMs(),
                    leaseThresholdMs: self.engineLeaseThresholdMs)
                if decision == .ready || decision == .start || decision == .resume {
                    self.holdResidencyForBackgroundDelivery()
                }
                switch decision {
                case .ready:
                    if prepared { self.appendStatus("Queued delivery: engine ready, delivering") }
                    await self.flushPendingRecoveryUIActions()
                    return
                case .start:
                    // start/adoption owns retries. Never boot twice from one task.
                    guard !prepared else { return }
                    prepared = true
                    self.appendStatus("Queued delivery: preparing the engine")
                    if self.isAppForeground {
                        await self.start(autoRecover: true)
                    } else {
                        // I3: a background boot has exactly one entry.
                        _ = await EngineLaunchOrchestrator.shared.wake(.engineRecovered, lease: nil)
                    }
                    guard !Task.isCancelled, !self.queuedPreparationPaused else { return }
                case .resume:
                    guard !prepared, let host = self.host else { return }
                    prepared = true
                    self.appendStatus("Queued delivery: resuming the parked engine")
                    if self.isAppForeground {
                        await self.resumeHost(host)
                    } else {
                        _ = await EngineLaunchOrchestrator.shared.wake(.engineRecovered, lease: nil)
                    }
                    guard !Task.isCancelled, !self.queuedPreparationPaused else { return }
                case .deferred:
                    self.appendStatus("Queued delivery saved; waiting for foreground or a resident keep-alive")
                    return
                case .needsAttention:
                    self.appendStatus("Queued delivery saved; engine recovery requires user attention")
                    return
                case .wait:
                    do { try await Task.sleep(for: .milliseconds(100)) }
                    catch { return }
                }
            }
            self.appendStatus("Queued delivery saved; engine preparation is still waiting on lifecycle readiness")
        }
    }

    /// Background delivery borrowed another owner's resident audio (a connected
    /// board). Take this model's own keep-alive for the turn, so the existing
    /// turn-end path decides whether to park and the foreground return releases it.
    private func holdResidencyForBackgroundDelivery() {
        guard UIApplication.shared.applicationState == .background,
              backgroundKeepAlive, !keepingAlive else { return }
        do {
            try beginKeepAlive()
            appendStatus("Background delivery: keep-alive audio held for the queued turn")
        } catch {
            appendStatus("Background delivery: keep-alive failed (\(NativeLogRedaction.error(error)))")
        }
    }

    /// Releases a latched host transition after a bound the host's own
    /// drain/hello timeouts cannot exceed, so a wedged host fails loud on the
    /// status line instead of pinning the composer at "处理中" forever.
    private func transitionWatchdog(seconds: UInt64, label: String) -> Task<Void, Never> {
        Task { [weak self] in
            try? await Task.sleep(nanoseconds: seconds * 1_000_000_000)
            guard !Task.isCancelled, let self, self.hostLifecycleTransition else { return }
            self.hostLifecycleTransition = false
            self.appendStatus("\(label) did not finish in time; the host transition was released")
        }
    }

    /// Reconciles `turnRunning` with the host after a park/resume cycle.
    ///
    /// A parked host drains and cancels its open turn; the terminal event can
    /// be lost across the resume, which used to leave this app believing a
    /// turn was still running. Every later send was then queued behind a turn
    /// that no longer existed and every session switch was refused.
    private func reconcileTurnStateAfterResume() async {
        guard let sessionID else { return }
        do {
            let transport = try await transportForManagement()
            let value = try await transport.call("session/list", args: .object(["_request": .object([:])]))
            let running = (value["items"]?.arrayValue ?? []).first { item in
                item["sessionId"]?.stringValue == sessionID
            }?["running"]?.boolValue
            guard running == false, turnRunning else { return }
            finishStreamingAssistant()
            turnRunning = false
            syncIdleTimer()
            clearQueueLines()
            statusLine = "已恢复：上一次回合在后台被取消"
            appendStatus("Turn was cancelled while the app was in the background; state cleared")
        } catch {
            // A failed probe leaves the previous behaviour in place; the next
            // turn event or an explicit stop still corrects the state. The
            // failure is kept in the diagnostic log (it used to be silent).
            Self.appendDiagnostic("session/list resume probe failed: \(error)")
        }
    }

    /// The turn finished while the app was hidden: release the audio session
    /// and park the idle host so the keep-alive never outlives the work. While
    /// the TonoLink board's wake word is armed the host stays up instead: the
    /// next voice turn may arrive before the app returns (tonolink-board.md §4.1).
    private func finishBackgroundKeepAlive() async {
        let routineDueSoon = await botRuntime?.hasRoutineDueSoon() ?? false
        guard keepingAlive, !turnRunning, !botTurnsRunning, !routineDueSoon, let host else { return }
        if TonoLinkVoiceHost.shared.isArmed {
            Self.persistStatus("Turn finished in the background; the board's wake word is armed, keeping the host up")
            return
        }
        stopBackgroundHeartbeat()
        keepAlive.stop()
        keepingAlive = false
        BotPresenceCenter.shared.update(keepingAlive: false)
        appendStatus("Turn finished in the background; keep-alive audio stopped, parking the idle host")
        await parkHost(host)
    }

    /// Every 10 s while hidden: how many harness events arrived since the last
    /// beat. Written to the status log only (not the transcript), so the log
    /// answers "did the Worker keep working?" after the fact.
    private func startBackgroundHeartbeat() {
        backgroundHeartbeat?.cancel()
        let started = Date()
        backgroundHeartbeat = Task { [weak self] in
            var lastCount = self?.eventsHandled ?? 0
            while !Task.isCancelled {
                try? await Task.sleep(for: .seconds(10))
                guard let self, !Task.isCancelled else { return }
                let now = self.eventsHandled
                let elapsed = Int(Date().timeIntervalSince(started))
                // With an active audio session iOS reports the remaining time as
                // DBL_MAX (finite!); converting that to Int traps, so clamp.
                let remainingSeconds = UIApplication.shared.backgroundTimeRemaining
                let remaining = remainingSeconds > 1_000_000 ? "unlimited" : String(Int(max(0, min(remainingSeconds, 1_000_000))))
                Self.persistStatus("bg-heartbeat t=\(elapsed)s events+=\(now - lastCount) total=\(now) turnRunning=\(self.turnRunning) host=\(self.hostState) audio=\(self.keepAlive.isActive) remaining=\(remaining)")
                lastCount = now
            }
        }
    }

    private func stopBackgroundHeartbeat() {
        backgroundHeartbeat?.cancel()
        backgroundHeartbeat = nil
    }

    private func beginBackgroundTask() {
        guard backgroundTask == .invalid else { return }
        backgroundTask = UIApplication.shared.beginBackgroundTask(withName: "phone-dsh.chat.park") { [weak self] in
            Task { @MainActor in self?.endBackgroundTask() }
        }
    }

    private func endBackgroundTask() {
        guard backgroundTask != .invalid else { return }
        UIApplication.shared.endBackgroundTask(backgroundTask)
        backgroundTask = .invalid
    }

    /// Keeps the screen on while a turn runs so auto-lock does not park the
    /// host in the middle of a long task.
    private func syncIdleTimer() {
        UIApplication.shared.isIdleTimerDisabled = (turnRunning || botTurnsRunning) && host != nil
        syncContinuedTurn()
    }

    private var continuedTurnRunning: Bool {
        guard #available(iOS 26.0, *) else { return false }
        return (continuedTurnBox as? ContinuedTurnWindow)?.isRunning ?? false
    }

    /// Standby residency (PC-20261215-ios-continued-turn-window r2): while
    /// the engine is up, one continued-processing task keeps the process
    /// resident so work that arrives in the background (Bot routines,
    /// deliveries, remote tasks) still runs. It is opened from the foreground
    /// (iOS refuses a background submission), survives turn boundaries, and
    /// ends only when the engine stops/parks, iOS expires it, or the user
    /// stops it from the system UI. After an expiry the next foreground
    /// return opens a new one. The silent-audio keep-alive stays the fallback.
    private func syncContinuedTurn() {
        guard #available(iOS 26.0, *) else { return }
        let window = continuedTurnBox as? ContinuedTurnWindow
        guard host != nil, !parked else {
            window?.finish(success: true)
            return
        }
        guard window == nil, !continuedTurnSuppressed,
              UIApplication.shared.applicationState == .active else { return }
        let started = Date()
        let startEvents = eventsHandled
        continuedTurnEventMark = eventsHandled
        let (opened, error) = ContinuedTurnWindow.begin(
            title: Self.continuedTurnTitle(busy: turnRunning || botTurnsRunning),
            subtitle: NativeText("已开始", "Started"),
            probe: { [weak self] in
                guard let self else {
                    return ContinuedTurnLiveness(working: false, advanced: false, title: "", subtitle: "")
                }
                let now = self.eventsHandled
                let advanced = now != self.continuedTurnEventMark || self.hostState == "running"
                self.continuedTurnEventMark = now
                let minutes = Int(Date().timeIntervalSince(started) / 60)
                let busy = self.turnRunning || self.botTurnsRunning
                return ContinuedTurnLiveness(
                    working: self.host != nil && !self.parked,
                    advanced: advanced,
                    title: Self.continuedTurnTitle(busy: busy),
                    subtitle: Self.continuedTurnSubtitle(busy: busy, minutes: minutes, events: now - startEvents))
            },
            onLaunched: { [weak self] in
                self?.appendStatus("Continued-processing task launched; progress shows on the lock screen / Dynamic Island once the app leaves the foreground")
            },
            onExpired: { [weak self] in self?.continuedTurnEnded(expired: true) },
            onFinished: { [weak self] in self?.continuedTurnEnded(expired: false) })
        guard let opened else {
            continuedTurnSuppressed = true
            appendStatus("Continued-processing task refused (\(error ?? "unknown")); the audio keep-alive remains the fallback")
            return
        }
        continuedTurnBox = opened
        appendStatus("Continued-processing standby task submitted (keeps the engine resident in the background)")
    }

    /// System UI copy for the continued-processing task (i18n README §9:
    /// iOS copy goes through `NativeText`; the brand name is the same in both).
    private static func continuedTurnTitle(busy: Bool) -> String {
        busy ? NativeText("XiaoZhi Bot 正在执行任务", "XiaoZhi Bot is working on a task")
             : NativeText("XiaoZhi Bot 后台待命中", "XiaoZhi Bot is standing by")
    }

    private static func continuedTurnSubtitle(busy: Bool, minutes: Int, events: Int) -> String {
        // The system "Stop" button next to this text ends the task and the
        // engine with it; it cannot be hidden, so the copy warns against it.
        busy ? NativeText("已运行 \(minutes) 分钟 · 请勿点「停止」，否则任务中断",
                          "Running \(minutes) min · Don't tap Stop, it ends the task")
             : NativeText("已在线 \(minutes) 分钟 · 请勿点「停止」，否则小智离线",
                          "Online \(minutes) min · Don't tap Stop, it takes XiaoZhi offline")
    }

    /// The window closed. In the background nothing else holds the process
    /// unless the audio keep-alive took over, so park the host the same way an
    /// ordinary background entry does (a running turn is drained/cancelled).
    private func continuedTurnEnded(expired: Bool) {
        continuedTurnBox = nil
        if expired {
            // No new submission until the user brings the app back.
            continuedTurnSuppressed = UIApplication.shared.applicationState != .active
            appendStatus("Continued-processing task ended by iOS (stopped by the user or progress stalled)")
        }
        guard UIApplication.shared.applicationState == .background,
              !keepingAlive, !parked, let host else { return }
        Task { @MainActor [weak self] in
            guard let self, !self.keepingAlive, !self.parked else { return }
            self.appendStatus(expired
                ? "Continued-processing task expired in the background; parking the host"
                : "Continued-processing task released in the background; parking the host")
            await self.parkHost(host)
        }
    }

    private func observeHost(_ host: PhoneDSHHost) {
        PhoneExternalAppHandoff.willOpen = { [weak self] in self?.prepareForExternalAppHandoff() }
        PhoneExternalAppHandoff.didOpen = { [weak self] opened in self?.externalAppHandoffFinished(opened: opened) }
        hostEventTask?.cancel()
        let stream = host.eventStream()
        hostEventTask = Task { [weak self] in
            for await event in stream {
                guard let self else { return }
                switch event {
                case .stateChanged(_, let to):
                    self.hostState = "\(to)"
                    self.syncContinuedTurn()
                    if to == .failed {
                        self.hostDidFail(host)
                    }
                case .hostTransition(let record):
                    // `HostState.backoff` maps to facade `.starting`, which is
                    // already active during `.recovering`, so `.stateChanged`
                    // never fires on `.recovering -> .backoff`. Observe the
                    // controller transition directly instead.
                    if record.to == .backoff {
                        Task { @MainActor [weak self] in
                            guard let self else { return }
                            guard !self.hostLifecycleTransition else { return }
                            guard UIApplication.shared.applicationState == .active else { return }
                            await self.recoverLiveHostFromBackoffIfNeeded(
                                host, reason: "host-transition-backoff")
                        }
                    }
                case .error(let message):
                    // The friendly summary alone made a WAL recovery failure
                    // look like a model-service error, so keep the host event
                    // fingerprint for correlation; the raw text stays on screen.
                    Self.appendDiagnostic("host error: \(NativeLogRedaction.value(message))")
                    if self.isHostRecovering {
                        // A resume timeout is expected on the rebuild path; its
                        // English engine text must not become the user-facing
                        // error. The rebuild either clears it or shows the
                        // explicit Chinese manual-restart message.
                        self.appendStatus("Host error during recovery; the rebuild owns the outcome")
                    } else {
                        self.reportError("引擎报错：\(Self.condensed(message))")
                    }
                case .webContentTerminated(let count):
                    self.restartPolicySawTermination = true
                    self.resourceMeter.recordWebContentTermination()
                    self.appendStatus("WebContent terminated (\(count)); the host restarts the Worker")
                case .console(let payload):
                    // The engine's visibility warning is a static diagnostic.
                    // Only the enum token reaches the status log: no paths, no
                    // page content.
                    if let token = ChatResumeRecovery.visibilityToken(
                        fromConsoleText: payload.text) {
                        self.appendStatus("webview-visibility=\(token)")
                    } else if payload.text.hasPrefix("park-timing ") {
                        self.appendStatus(payload.text)
                    } else if payload.text.contains("host VFS resource refusal")
                        || payload.text.contains("VfsRefusalError") {
                        switch self.vfsRefusalReportLimiter.evaluate(consoleText: payload.text) {
                        case .report(let summary):
                            self.appendStatus("vfs-refusal: \(summary.redactedSummary)")
                            Task { @MainActor [weak self] in
                                await self?.recoverFromSessionQuotaRefusalIfOrphansExist()
                            }
                        case .suppressed:
                            break
                        }
                    }
                case .restarted:
                    self.restartPolicyHighSamples = 0
                    self.restartPolicySawTermination = false
                    self.startedAt = Date()
                    self.appendStatus("Worker restarted; the session resumes from the WAL")
                    // A restart during the first history load leaves the
                    // session open without a transcript; re-open after the
                    // Worker has settled. A completed adoption is a no-op.
                    self.scheduleSessionReload(reason: "Worker restarted without a transcript",
                                               delay: ChatSessionReload.retryDelay)
                default:
                    break
                }
            }
        }
    }

    private func hostDidFail(_ failed: PhoneDSHHost) {
        guard host === failed else { return }
        // The host is gone but the session id is still valid: persist the text
        // that was on screen before the adoption failure clears local state.
        flushStreamingText()
        flushStreamDraft(immediately: true)
        anchor.shutdown()
        cancelBackoffRetry()
        cancelSessionReload()
        pumpTask?.cancel(); pumpTask = nil
        eventStreamRecovering = false
        hostEventTask?.cancel(); hostEventTask = nil
        host = nil
        failedHost = failed
        engineNeedsReset = true
        harness = nil
        sessionID = nil
        transcriptReady = false
        pendingPermission = nil
        pendingQuestion = nil
        availableAccessModes = []
        currentAccessMode = nil
        accessModeError = nil
        accessModeLoading = false
        startedAt = nil
        // A failed host never sends the open turn's `turn/end`: settle the
        // turn here, or "已排队" and running tool rows stay on screen and the
        // prompt cannot be retried (field report after a failed park).
        finishStreamingAssistant()
        finishStreamingReasoning()
        if turnRunning {
            for index in items.indices where items[index].toolState == .running {
                items[index].toolState = .stopped
            }
            failedPrompt = lastPrompt
            failedItemID = items.last(where: { if case .user = $0.kind { return true }; return false })?.id
        }
        queueLines.removeAll()
        turnRunning = false
        parked = false
        foregroundResumeRequested = false
        backgroundParkRequested = false
        hostLifecycleTransition = false
        if keepingAlive {
            stopBackgroundHeartbeat()
            keepAlive.stop()
            keepingAlive = false
            BotPresenceCenter.shared.update(keepingAlive: false)
            endBackgroundTask()
        }
        syncIdleTimer()
    }

    // MARK: Unattended test hook

    /// Launch-time automation for device tests driven from the Mac.
    ///
    /// - `PDSH_CHAT_AUTOSTART=1` starts the host as soon as its anchor is in a
    ///   window and, when `PDSH_CHAT_AUTOPROMPT` is set, sends that prompt.
    /// - `PDSH_CHAT_AUTOSTOP=1` stops the host first and then sends the
    ///   prompt: that is the "typing boots the engine" path a person hits after
    ///   stopping it by hand, and `devicectl` cannot tap the composer.
    /// - `PDSH_CHAT_AUTORESTART=1` reports the launch-path acknowledgement of a
    ///   persisted `Failed` controller (`start(autoRecover:)`).
    ///
    /// `devicectl device process launch --environment-variables` supplies
    /// these; the model key still comes from the provider settings.
    private var autostartDone = false

    func autostartIfRequested() {
        guard !autostartDone else { return }
        let environment = ProcessInfo.processInfo.environment
        let autostart = environment["PDSH_CHAT_AUTOSTART"] == "1"
        let autostop = environment["PDSH_CHAT_AUTOSTOP"] == "1"
        guard autostart || autostop else { return }
        autostartDone = true
        let prompt = environment["PDSH_CHAT_AUTOPROMPT"]
        let autoRestart = environment["PDSH_CHAT_AUTORESTART"] == "1"
        Task { [weak self] in
            // The anchor view attaches to its window a moment after onAppear.
            for _ in 0..<20 {
                if self?.anchor.isInWindow == true { break }
                try? await Task.sleep(for: .milliseconds(250))
            }
            guard let self else { return }
            appendStatus("Autostart requested by the launch environment")
            // The page starts the host on appear too; wait for that start to
            // release the gate so this hook judges a settled state.
            for _ in 0..<40 {
                if !busy { break }
                try? await Task.sleep(for: .milliseconds(250))
            }
            if autostart, !isStarted {
                await start(autoRecover: true)
            }
            if autoRestart {
                appendStatus("Auto restart: engineNeedsReset=\(engineNeedsReset) started=\(isStarted)")
            }
            if autostop, isStarted {
                await stop()
                appendStatus("Autostop requested by the launch environment; the send below must boot the engine")
            }
            if let prompt, !prompt.isEmpty {
                var sent = false
                // onAppear may still be booting the host/session. Wait for the
                // chat transport before dispatching an unattended test prompt.
                for _ in 0..<300 {
                    if canSend { sent = await send(prompt); break }
                    guard busy || isStarted else { break }
                    try? await Task.sleep(for: .milliseconds(200))
                }
                if !sent { appendStatus("Autoprompt not sent: the chat session did not become ready") }
                appendStatus("Autostart prompt delivered=\(sent) started=\(isStarted)")
            }
        }
    }

    // MARK: Turns

    func send(_ text: String) async -> Bool {
        await send(text, attachments: [])
    }

    /// 重发时把 `reusing` 传进来:仍用原来那条气泡,不再长出一行。
    func send(_ text: String, attachments: [HarnessAttachment], reusing itemID: String? = nil) async -> Bool {
        MainThreadHangMonitor.mark("send.start")
        defer { MainThreadHangMonitor.mark("send.end") }
        let prompt = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !prompt.isEmpty || !attachments.isEmpty else { return false }
        if pcRuntime != nil {
            return await sendDirect(prompt, attachments: attachments, reusing: itemID)
        }
        return await enqueueSend(prompt, attachments: attachments, reusing: itemID)
    }

    /// Captured at wake, before recognition/unlock can change the selected session.
    func voiceDestination() -> String? {
        guard pcRuntime == nil else { return nil }
        let target = currentSessionID ?? WorkspaceStorage.currentSessionID(for: .phone)
        guard let target, !DeviceSessionCoordinator.shared.isDeviceSession(target) else { return nil }
        return target
    }

    /// Admits one TonoLink voice request to the external admission journal
    /// (spec/host/v1/external-admission.md; PC-20261116-external-admission §2.1), then runs
    /// one dispatch pass so the record is handed to its fixed target. The outcome carries a
    /// receipt only for `admitted` / `duplicate`; nil means admission was not attempted.
    func admitVoice(_ text: String, requestID: String, target: ExternalAdmissionTarget,
                    boardName: String) async -> ExternalAdmissionOutcome? {
        // A locked phone still admits: the journal write itself decides whether storage is
        // available, and delivery waits for the unlock (``queuedDeliveryEligible``).
        guard !Task.isCancelled, pcRuntime == nil else { return nil }
        if case .dshSession(let sessionID) = target,
           DeviceSessionCoordinator.shared.isDeviceSession(sessionID) {
            return nil
        }
        let nowMs = ExternalAdmissionJournal.nowMs()
        let outcome = await externalAdmissions.admit(
            .tonoLinkVoice(boardName: boardName, requestID: requestID, target: target,
                           text: text.trimmingCharacters(in: .whitespacesAndNewlines),
                           nowMs: nowMs),
            nowMs: nowMs)
        guard outcome.receipt != nil else {
            appendStatus("External admission refused: \(outcome.result.rawValue)")
            return outcome
        }
        // The journal owns the request from here; the pass is not cancelled with the voice turn.
        await scheduleExternalAdmissionPass().value
        return outcome
    }

    // MARK: External admission (P06, external-admission-v1)

    /// Joins the single dispatch chain: a pass that has not started yet is shared, and a new
    /// one starts only after the pass in flight ends, so a record is never handed over twice
    /// by two passes. Called at launch, on unlock, on foreground return, after an admission,
    /// at a turn end and when a Bot unit becomes available. It starts no timer.
    @discardableResult
    func scheduleExternalAdmissionPass() -> Task<Void, Never> {
        if admissionPassQueued, let queued = admissionPassTask { return queued }
        let previous = admissionPassTask
        admissionPassQueued = true
        let task = Task { @MainActor [weak self] in
            await previous?.value
            guard let self else { return }
            self.admissionPassQueued = false
            await self.runExternalAdmissionPass()
        }
        admissionPassTask = task
        return task
    }

    /// external-admission.md §4: sweep, then hand over at most 16 ready records in FIFO
    /// order. Waiting for an engine, a Bot unit or the unlock changes nothing in a record.
    private func runExternalAdmissionPass() async {
        guard pcRuntime == nil else { return }
        let nowMs = ExternalAdmissionJournal.nowMs()
        let pending = await externalAdmissions.sweptPendingRecords(nowMs: nowMs)
        // v1.1 §4: a record that is only waiting for execution conditions is skipped and
        // does not use one of the pass's 16 places.
        // An `account:` record (a task from the phone task queue) is dispatched only while
        // its account is the signed-in one; any other account's record waits.
        let accountPrincipal = await CloudTaskAccount.signedInPrincipal()
        let batch = ExternalAdmissionPolicy.dispatchOrder(pending, nowMs: nowMs) { record in
            if ExternalAdmissionPolicy.isWaitingForAccount(record, signedInPrincipal: accountPrincipal) {
                return true
            }
            if case .bot(let botID) = record.target,
               case .waiting = BotProductionHub.shared.admissionTarget(for: botID) {
                return true
            }
            return false
        }
        for record in batch {
            // §4: immediately before each dispatch, an `account:` principal must still be
            // the signed-in account (a sign-out may have happened during this pass).
            if record.principal != "local",
               ExternalAdmissionPolicy.isWaitingForAccount(
                   record, signedInPrincipal: await CloudTaskAccount.signedInPrincipal()) {
                continue
            }
            switch record.target {
            case .dshSession(let sessionID):
                await dispatchAdmission(record, toSession: sessionID)
            case .bot(let botID):
                await dispatchAdmission(record, toBot: botID)
            }
        }
        await settleLinkedAdmissions()
    }

    /// Hands a `dsh-session` record to the send outbox with `rpcId = downstreamId`; the
    /// existing enqueue joins the single queued-delivery preparation. A recovered
    /// `dispatching` record repeats this with the same id and the outbox de-duplicates.
    private func dispatchAdmission(_ record: ExternalAdmissionRecord,
                                   toSession sessionID: String) async {
        guard let live = try? await externalAdmissions.beginDispatch(record.admissionId),
              let text = live.text else { return }
        let held = await enqueueSend(text, attachments: [], reusing: nil,
                                     pinnedSession: sessionID, requestID: live.downstreamId)
        if held {
            _ = try? await externalAdmissions.markLinked(live.admissionId)
        } else if !Task.isCancelled {
            _ = try? await externalAdmissions.recordDispatchFailure(
                live.admissionId, error: "downstream_unavailable")
        }
    }

    /// Hands a `bot` record to that Bot's user-action path with `nonce = downstreamId`,
    /// only while its unit is already running. The journal never starts the engine or a unit.
    private func dispatchAdmission(_ record: ExternalAdmissionRecord,
                                   toBot botID: String) async {
        switch BotProductionHub.shared.admissionTarget(for: botID) {
        case .waiting:
            return
        case .missing:
            _ = try? await externalAdmissions.fail(record.admissionId, reason: "target_missing")
        case .ready(let model):
            guard let live = try? await externalAdmissions.beginDispatch(record.admissionId),
                  let text = live.text else { return }
            if await model.sendAdmitted(text: text, nonce: live.downstreamId) == .accepted {
                _ = try? await externalAdmissions.markLinked(live.admissionId)
            } else {
                _ = try? await externalAdmissions.recordDispatchFailure(
                    live.admissionId, error: "downstream_unavailable")
            }
        }
    }

    /// `linked → completed | failed` needs the downstream owner's own terminal evidence: the
    /// journaled user message with this `rpcId` and its turn's end, read from the engine's
    /// active session only. A `bot` record has no contract-defined read-back and stays `linked`.
    private func settleLinkedAdmissions() async {
        guard let active = sessionID, currentSessionID == nil || currentSessionID == active else {
            return
        }
        let ended = Set(turnEndTimes.keys)
        let failed = Set(turnEndReasons.compactMap { $0.value == "completed" ? nil : $0.key })
        for record in await externalAdmissions.linkedRecords() {
            guard record.target == .dshSession(sessionId: active) else { continue }
            switch ExternalAdmissionSettlement.resolve(
                downstreamId: record.downstreamId, items: items,
                endedTurns: ended, failedTurns: failed) {
            case .completed:
                _ = try? await externalAdmissions.complete(record.admissionId)
            case .failed:
                _ = try? await externalAdmissions.fail(record.admissionId, reason: "turn_failed")
            case .pending:
                break
            }
        }
    }

    /// The journal the phone task queue admits into (spec/v1/cloud-tasks.md §7).
    var externalAdmissionJournal: ExternalAdmissionJournal { externalAdmissions }

    /// Whether a phone-task target exists, answered without booting anything. A running
    /// engine's own `session/list` is the authority for a session; while it is not running
    /// only a positive answer is possible (the selected session, or the last successful
    /// `session/list` the app cached). The read-only materialized projection is never asked:
    /// it must not decide an admission (wal.md §11). The Bot roster answers once it is loaded.
    func cloudTaskTargetPresence(_ target: ExternalAdmissionTarget) async -> CloudTaskTargetPresence {
        guard pcRuntime == nil else { return .unknown }
        switch target {
        case .bot(let botID):
            guard let roster = botRuntime?.rosterModel ?? BotProductionHub.shared.roster,
                  !roster.bots.isEmpty else { return .unknown }
            return roster.bots.contains(where: { $0.id == botID }) ? .present : .absent
        case .dshSession(let id):
            // A device-task session takes no outside request (same rule as a voice turn).
            // It exists, so it is not reported missing either: the task stays with the cloud.
            if DeviceSessionCoordinator.shared.isDeviceSession(id) { return .unknown }
            // A parked host is not asked: the call would wait for a resume nobody requested.
            if executionEligible, host != nil, !parked, let transport = try? await transportForManagement(),
               let value = try? await transport.call("session/list",
                                                     args: .object(["_request": .object([:])])),
               let rows = value["items"]?.arrayValue {
                return rows.contains { $0["sessionId"]?.stringValue == id } ? .present : .absent
            }
            if id == currentSessionID || id == sessionID
                || id == WorkspaceStorage.currentSessionID(for: .phone) {
                return .present
            }
            if let data = UserDefaults.standard.data(
                   forKey: WorkspaceStorageKeys.sessionSnapshotKey(for: .phone)),
               let cached = CachedSessionSnapshotCodec.decode(data)?.snapshot,
               cached.sessions.contains(where: { $0.id == id }) {
                return .present
            }
            return .unknown
        }
    }

    /// A deleted Bot can no longer take its admitted requests (external-admission.md §3).
    func withdrawExternalAdmissions(forDeletedBot botID: String) {
        guard pcRuntime == nil else { return }
        Task { [externalAdmissions] in
            _ = await externalAdmissions.withdraw(target: .bot(botId: botID))
        }
    }

    func voiceProgress(_ request: NativeVoiceRequest) -> NativeVoiceProgress {
        guard currentSessionID == nil || currentSessionID == request.sessionID else {
            return .unavailable
        }
        guard sessionID == request.sessionID else { return .queued }
        return NativeVoiceProgress.resolve(request: request, items: items,
            endedTurns: Set(turnEndTimes.keys),
            failedTurns: Set(turnEndReasons.compactMap {
                $0.value == "completed" ? nil : $0.key
            }))
    }

    var voiceExecutionDeferred: Bool {
        queuedPreparationPaused || engineNeedsReset || !queuedDeliveryEligible
    }

    /// The engine is booting, resuming or rebuilding for queued work; a voice
    /// wait must not time out on that bounded preparation.
    var voicePreparing: Bool {
        recoveryFlushTask != nil || isStartingEngine || hostLifecycleTransition || engineRebuildInProgress
    }

    /// Changes whenever ``voiceProgress(_:)`` could change, so a waiting voice
    /// turn re-derives progress only after an event, a session switch or a turn boundary.
    var voiceObservationKey: String {
        "\(eventsHandled)|\(items.count)|\(turnBoundaryRevision)|\(sessionID ?? "")|\(currentSessionID ?? "")"
    }

    /// The pre-W1 direct send is retained only for the PC backend.
    /// All accepted local sends use the durable outbox.
    private func sendDirect(_ prompt: String, attachments: [HarnessAttachment],
                            reusing itemID: String?) async -> Bool {
        // Sending is the clearest signal that the engine is wanted. Boot it
        // here (the transcript stays visible from the cache meanwhile) instead
        // of silently dropping the message because nothing is running.
        if !isStarted, !busy {
            await ensureEngineRunning()
        }
        guard canSend, let harness, let sessionID else { return false }
        busy = true
        defer { busy = false }
        let (fingerprint, requestID) = Self.retryableRequest(
            operation: "prompt", text: prompt, attachments: attachments,
            scope: backendID.storageScope, sessionID: sessionID)
        let dispatchStart = ProcessInfo.processInfo.systemUptime
        // Sending while no turn is open starts a new turn, which supersedes the
        // previous interrupted turn's draft. A send during a running turn may
        // only be queued, so its live draft must stay.
        let supersedesPreviousTurn = !turnRunning
        Self.persistStatus("latency client-observed phase=prompt-rpc-start request=\(requestID)")
        do {
            try await harness.send(.prompt(text: prompt, attachments: attachments, requestID: requestID), to: sessionID)
            Self.persistStatus("latency client-observed phase=prompt-rpc-accepted request=\(requestID) elapsed_ms=\(Int((ProcessInfo.processInfo.systemUptime - dispatchStart) * 1000))")
            Self.completeRetryableRequest(fingerprint: fingerprint, requestID: requestID)
            if supersedesPreviousTurn {
                // The prompt is accepted, so the old draft can no longer be
                // shown beside this turn. Drop both the painted row and the
                // file before the new stream starts writing a fresh row.
                streamDraftTracker.clearAll()
                items.removeAll { $0.isInterruptedDraft }
                NativeStreamDraftStore.shared.delete(backend: backendID,
                                                     sessionID: sessionID)
            }
            // The drawer needs a readable row before DSH publishes its own
            // title projection.
            SessionTitleHints.remember(prompt, for: sessionID, backend: backendID)
            let attachmentLabel = attachments.map { "[\($0.name)]" }.joined(separator: " ")
            let visiblePrompt = [prompt, attachmentLabel].filter { !$0.isEmpty }.joined(separator: "\n")
            var input = ChatItem(id: itemID ?? "\(sessionID):prompt:\(requestID)",
                                 kind: .user, title: "You", text: visiblePrompt)
            input.promptRequestID = requestID
            NativeTranscriptProjector.acceptInput(input, in: &items)
            turnRunning = true
            syncIdleTimer()
            clearError()
            lastPrompt = (prompt, attachments)
            lastPromptRequestID = requestID
            return true
        } catch {
            Self.persistStatus("latency client-observed phase=prompt-rpc-failed request=\(requestID) elapsed_ms=\(Int((ProcessInfo.processInfo.systemUptime - dispatchStart) * 1000))")
            syncIdleTimer()
            reportError("消息发送失败：\(Self.condensed(String(describing: error)))")
            return false
        }
    }

    /// Durably enqueue one prompt (text and/or attachment references) and
    /// return immediately. Delivery is a separate step (`drainSendOutbox`); a
    /// crash at any point before the authoritative message leaves the files
    /// for the next launch.
    private func enqueueSend(_ prompt: String, attachments: [HarnessAttachment],
                             reusing itemID: String?, pinnedSession: String? = nil,
                             requestID: String? = nil) async -> Bool {
        let stopRevision = explicitStopRevision
        guard !prompt.isEmpty || !attachments.isEmpty else { return false }
        // The first-ever foreground send establishes a target, but never submits
        // directly. No target/storage means no durable acceptance.
        if pinnedSession == nil, currentSessionID == nil, sessionID == nil,
           WorkspaceStorage.currentSessionID(for: .phone) == nil {
            await ensureEngineRunning()
        }
        guard !Task.isCancelled,
              let target = pinnedSession ?? currentSessionID ?? sessionID
                ?? WorkspaceStorage.currentSessionID(for: .phone) else { return false }
        // A retry of the same failed row keeps the original rpcId so the
        // authority de-duplicates instead of appending a second message.
        let reuseRequestID = requestID ?? itemID.flatMap { id in
            items.first(where: { $0.id == id })?.promptRequestID
        }
        let entry: SendOutboxEntry
        do {
            if let reuseRequestID, let existing = await sendOutbox.entry(rpcId: reuseRequestID) {
                guard existing.sessionId == target, existing.text == prompt else { return false }
                // An ambiguous submit is never made retryable by a UI/voice retry.
                // Only authoritative reconciliation may settle it.
                entry = existing
            } else {
                entry = try await sendOutbox.enqueue(
                    sessionID: target, text: prompt,
                    attachments: attachments.map { Self.outboxAttachment($0) },
                    backend: .local,
                    rpcId: reuseRequestID)
            }
        } catch {
            reportError("消息队列不可用：\(Self.condensed(String(describing: error)))")
            return false
        }
        let rowID = itemID ?? "\(target):prompt:\(entry.rpcId)"
        var input = ChatItem(id: rowID, kind: .user, title: "You",
                             text: Self.visiblePrompt(prompt, attachments: attachments))
        input.promptRequestID = entry.rpcId
        // A send pinned to another session (voice captured at wake) must not
        // become the retry target of the session on screen.
        if currentSessionID == target {
            NativeTranscriptProjector.acceptInput(input, in: &items)
            markQueued(itemID: rowID, requestID: entry.rpcId)
            lastPrompt = (prompt, attachments)
            lastPromptRequestID = entry.rpcId
        }
        clearError()
        syncIdleTimer()
        SessionTitleHints.remember(prompt, for: target, backend: backendID)
        await refreshQueuedSendCount()
        if explicitStopRevision == stopRevision { queuedPreparationPaused = false }
        // Durable admission precedes preparation; a parked Host is not ready
        // merely because its object exists. Background work waits without booting.
        scheduleRecoveryQueueFlush()
        return true
    }

    /// The same visible label `sendDirect` has always shown for attachments.
    private nonisolated static func visiblePrompt(_ prompt: String,
                                                   attachments: [HarnessAttachment]) -> String {
        let label = attachments.map { "[\($0.name)]" }.joined(separator: " ")
        return [prompt, label].filter { !$0.isEmpty }.joined(separator: "\n")
    }

    private nonisolated static func outboxAttachment(
        _ attachment: HarnessAttachment) -> SendOutboxAttachmentInput {
        SendOutboxAttachmentInput(
            kind: SendOutboxAttachmentKind(mimeType: attachment.mimeType),
            contentType: attachment.mimeType,
            filename: attachment.name,
            data: attachment.data)
    }

    /// Reads the verified bytes for one entry. Returns nil after recording an
    /// internal `attachment_missing` / `attachment_digest_mismatch`; the entry
    /// stays queued (or outcomeUnknown) and is never sent text-only.
    private func dispatchAttachments(for entry: SendOutboxEntry) async -> [HarnessAttachment]? {
        guard let attachments = entry.attachments, !attachments.isEmpty else { return [] }
        do {
            let loaded = try await sendOutbox.verifiedAttachmentData(rpcId: entry.rpcId)
            return loaded.map {
                HarnessAttachment(name: $0.attachment.filename,
                                  mimeType: $0.attachment.contentType,
                                  data: $0.data)
            }
        } catch let error as SendOutboxError {
            let failure: SendOutboxAttachmentFailure
            switch error {
            case .attachmentMissing:
                failure = .missing
            case .attachmentDigestMismatch:
                failure = .digestMismatch
            default:
                return nil
            }
            _ = try? await sendOutbox.recordAttachmentFailure(
                rpcId: entry.rpcId, failure: failure)
            return nil
        } catch {
            return nil
        }
    }

    private func refreshQueuedSendCount() async {
        let entries = await sendOutbox.entries()
        queuedSendCount = entries.filter {
            $0.state == .queued || $0.state == .submitting
                || $0.state == .accepted || $0.state == .outcomeUnknown
        }.count
        let lost = entries.filter { $0.state == .targetLost }
        if lost != lostSends { lostSends = lost }
        // A durable file is a delivered message waiting for its delete; it
        // still needs one drain pass after the engine answers. A lost entry
        // needs none: it waits for the person, not for the engine.
        outboxNeedsDrain = entries.contains { $0.state != .targetLost }
    }

    /// Delivers queued entries in per-session FIFO order. A target that is not
    /// the engine's active session is activated only when no turn is running;
    /// otherwise the entry stays queued and is delivered after the turn.
    private func drainSendOutbox() async {
        guard pcRuntime == nil, !isDrainingOutbox else { return }
        isDrainingOutbox = true
        defer { isDrainingOutbox = false }
        let entries = await sendOutbox.entries()
        guard entries.contains(where: { $0.state != .targetLost }) else {
            await refreshQueuedSendCount()
            return
        }
        guard host != nil, !busy, !hostLifecycleTransition, !parked, !engineNeedsReset,
              queuedDeliveryEligible else {
            await refreshQueuedSendCount()
            return
        }
        outboxHolds.beginPass(incarnation: engineIncarnation)
        for entry in entries {
            if entry.state == .durable {
                _ = try? await sendOutbox.deleteIfDurable(rpcId: entry.rpcId)
                continue
            }
            guard entry.state == .queued || entry.state == .submitting
                    || entry.state == .accepted
                    || entry.state == .outcomeUnknown else { continue }
            if entry.state != .queued {
                if entry.state == .submitting {
                    // A process that died mid-submit left this state. Treat it
                    // as outcomeUnknown and read the authority back before any
                    // resend; never auto-resend.
                    _ = try? await sendOutbox.markOutcomeUnknown(
                        rpcId: entry.rpcId,
                        lastError: "resumed after a crash mid-submit")
                }
                await reconcileOutboxEntry(entry)
                continue
            }
            // The engine said this entry's session is gone: the entry leaves
            // the queue as targetLost and waits for the person (§10 Lost target).
            if outboxHolds.provesTargetLost(entry) {
                await markOutboxTargetLost(entry)
                continue
            }
            // host/v1 §10: FIFO per session, sessions independent. A session
            // that could not be activated holds only its own later entries.
            if outboxHolds.isHeld(entry.sessionId) { continue }
            if entry.sessionId != sessionID {
                guard !turnRunning, !keepingAlive else {
                    appendStatus("Queued delivery held: target session is not active (turnRunning=\(turnRunning) keepingAlive=\(keepingAlive) active=\(sessionID == nil ? "none" : "other"))")
                    break
                }
                guard await activateSessionForOutbox(entry.sessionId) else {
                    if outboxHolds.provesTargetLost(entry) {
                        await markOutboxTargetLost(entry)
                        continue
                    }
                    if !outboxHolds.isHeld(entry.sessionId) {
                        appendStatus("Queued delivery held: target session could not be activated")
                    }
                    outboxHolds.hold(entry.sessionId)
                    continue
                }
            }
            guard let activeHarness = harness, let deliveryHost = host,
                  queuedEntryCanDispatch(entry) else {
                appendStatus("Queued delivery held: engine not dispatchable (harness=\(harness != nil) host=\(host != nil) eligible=\(queuedDeliveryEligible))")
                break
            }
            // Both the first attempt and every retry re-verify every byte
            // reference before submit. A missing or modified file blocks the
            // entry; it is never downgraded to a text-only send.
            guard let submittedAttachments = await dispatchAttachments(for: entry) else {
                continue
            }
            guard host === deliveryHost, queuedEntryCanDispatch(entry), !Task.isCancelled else { break }
            let submitted: SendOutboxEntry
            do {
                submitted = try await sendOutbox.markSubmitting(rpcId: entry.rpcId)
            } catch {
                continue
            }
            guard host === deliveryHost, queuedEntryCanDispatch(entry), !Task.isCancelled else {
                // This live branch has not called transport. A crash between these
                // writes stays unknown; restart never infers proof from lastError.
                do {
                    _ = try await sendOutbox.markOutcomeUnknown(rpcId: entry.rpcId,
                        lastError: "lifecycle changed before transport submission")
                    _ = try await sendOutbox.requeue(rpcId: entry.rpcId)
                } catch { }
                break
            }
            do {
                try await activeHarness.send(
                    .prompt(text: submitted.text, attachments: submittedAttachments,
                            requestID: submitted.rpcId),
                    to: submitted.sessionId)
                _ = try? await sendOutbox.markAccepted(rpcId: submitted.rpcId)
            } catch {
                _ = try? await sendOutbox.markOutcomeUnknown(
                    rpcId: submitted.rpcId,
                    lastError: Self.condensed(String(describing: error)))
                await reconcileOutboxEntry(submitted)
            }
        }
        await refreshQueuedSendCount()
        // A send that arrived while this drain was in flight must not wait for
        // an unrelated lifecycle event. Only reschedule when delivery can
        // actually progress now; a turn on another session waits for its own
        // turn-end callback.
        let remaining = await sendOutbox.pending()
        let attempted = Set(entries.map(\.rpcId))
        let newArrival = remaining.contains { $0.state == .queued && !attempted.contains($0.rpcId) }
        if newArrival { recoveryFlushRequested = true }
    }

    private func queuedEntryCanDispatch(_ entry: SendOutboxEntry) -> Bool {
        !queuedPreparationPaused && !engineNeedsReset && !busy && !parked
            && !hostLifecycleTransition && sessionID == entry.sessionId
            && queuedDeliveryEligible
    }

    /// Reads the same authority that makes an entry durable: the engine's
    /// inbox and history at one follow snapshot. A local cache is never proof.
    private func readBackOutboxEntry(_ entry: SendOutboxEntry) async -> SendOutboxReadBack {
        #if DEBUG
        if let injectedReadBack { return await injectedReadBack(entry) }
        #endif
        guard host != nil, !isReloadingSession else { return .inconclusive }
        do {
            let transport = try await transportForManagement()
            return try await SessionHistoryReader.readBack(
                rpcId: entry.rpcId, createdAtMs: entry.createdAtMs,
                sessionID: entry.sessionId, transport: transport)
        } catch {
            return .inconclusive
        }
    }

    private func reconcileOutboxEntry(_ stale: SendOutboxEntry) async {
        guard let entry = await sendOutbox.entry(rpcId: stale.rpcId),
              entry.state == .accepted || entry.state == .outcomeUnknown
                || entry.state == .submitting else { return }
        let unsettled = entry.state == .outcomeUnknown || entry.state == .submitting
        switch await readBackOutboxEntry(entry) {
        case .journaled:
            if unsettled { _ = try? await sendOutbox.markAccepted(rpcId: entry.rpcId) }
            _ = try? await sendOutbox.observeAuthoritativeUserMessage(rpcId: entry.rpcId)
        case .held:
            // The engine has it; the user/message follows its next turn start.
            if unsettled { _ = try? await sendOutbox.markAccepted(rpcId: entry.rpcId) }
        case .absent:
            // Proof of absence returns the entry to the queue with its original
            // rpcId (host contract §10). A submit that only just failed may
            // still land, so it settles first; the delay grows with attempts.
            guard entry.state == .outcomeUnknown else { break }
            let nowMs = Int64((Date().timeIntervalSince1970 * 1_000).rounded())
            let settledAtMs = (entry.outcomeUnknownAtMs ?? nowMs)
                + SendOutboxReadBack.settleDelayMs(attempts: entry.attempts)
            guard nowMs >= settledAtMs else {
                scheduleOutboxSettleFlush(afterMs: settledAtMs - nowMs)
                break
            }
            if (try? await sendOutbox.requeue(rpcId: entry.rpcId)) != nil {
                appendStatus("Queued delivery: read-back proved an unknown send absent; queued again with the same request")
                recoveryFlushRequested = true
            }
        case .inconclusive:
            // No read-back means stay put; never guess and resend.
            break
        }
        await refreshQueuedSendCount()
    }

    /// One wake-up for the earliest unknown send that still has to settle.
    private func scheduleOutboxSettleFlush(afterMs: Int64) {
        let delay = max(afterMs, 100)
        let deadline = Date().addingTimeInterval(Double(delay) / 1_000)
        if outboxSettleTask != nil, let current = outboxSettleDeadline, current <= deadline { return }
        outboxSettleTask?.cancel()
        outboxSettleDeadline = deadline
        // PLAN §2.9 I2: the wake time is durable on the host; the sleep below
        // is only the resident fast path.
        let dueAtMs = Int64(deadline.timeIntervalSince1970 * 1000)
        outboxSettleTask = Task { @MainActor [weak self] in
            // Durable before the sleep: the retry survives a suspension or a
            // kill instead of existing only in this process.
            await EngineLaunchOrchestrator.shared.upsertWakeDemand(
                WakeDemand(source: .hostRetry, key: "outboxSettle",
                           dueAtMs: dueAtMs, kind: .once, userVisible: false))
            do { try await Task.sleep(for: .milliseconds(delay)) } catch { return }
            guard let self else { return }
            self.outboxSettleTask = nil
            self.outboxSettleDeadline = nil
            Task { @MainActor in
                await EngineLaunchOrchestrator.shared.removeWakeDemand(
                    source: .hostRetry, key: "outboxSettle")
            }
            self.scheduleRecoveryQueueFlush()
        }
    }

    /// Activation for a queued send. It reuses the existing open/activate path
    /// so provider selection, projections and the pump land exactly as a tap.
    private func activateSessionForOutbox(_ id: String) async -> Bool {
        guard host != nil, !busy, !turnRunning, !keepingAlive,
              !hostLifecycleTransition else { return false }
        // Never steal the screen from a session the person is reading now.
        if let viewed = viewedSessionID, viewed != id { return false }
        if id == sessionID { return true }
        // The engine already said this session is gone; asking again would
        // only repaint its cached tail over the live page.
        if outboxHolds.isKnownMissing(id) { return false }
        busy = true
        defer { busy = false }
        do {
            let resolved = try await workspaceBackend.harness()
            self.harness = resolved
            let applied = try await openAndActivateSession(
                id: id, preset: nil, harness: resolved, isStillWanted: { true })
            if !applied { discardOutboxActivationPreview(id) }
            return applied && sessionID == id
        } catch {
            // `openAndActivateSession` painted the target's cached tail before
            // the open. Leaving it up kept 「显示上次对话 · 引擎后台启动中…」 on
            // screen and made `currentSessionID` (the preview) the target of
            // every new send, so they queued behind the same dead session.
            discardOutboxActivationPreview(id)
            if ChatSessionBoot.isMissingSession(error) {
                outboxHolds.markMissing(id)
                appendStatus("Queued send target is not in the engine; its queued entries become targetLost (session=\(id))")
            } else {
                appendStatus("Queued send activation failed: \(NativeLogRedaction.localizedError(error))")
            }
            return false
        }
    }

    /// `queued → targetLost` on the engine's `session/not-found` verdict for
    /// this engine incarnation. Any other state is left to its own rules.
    private func markOutboxTargetLost(_ entry: SendOutboxEntry) async {
        guard entry.state == .queued else { return }
        if (try? await sendOutbox.markTargetLost(rpcId: entry.rpcId)) != nil {
            appendStatus("Queued send marked targetLost: the engine has no session \(entry.sessionId)")
        }
    }

    /// The session a lost entry would be resent to: the one on screen. Nil
    /// when there is none (the button is disabled) or it is a device session.
    var lostSendResendTarget: String? {
        guard pcRuntime == nil,
              let target = currentSessionID ?? sessionID,
              !DeviceSessionCoordinator.shared.isDeviceSession(target) else { return nil }
        return target
    }

    /// The person tapped 「发到当前对话」 on a lost entry. A new entry for the
    /// session on screen is committed first; then the lost one is deleted.
    @discardableResult
    func resendLostSend(rpcId: String) async -> Bool {
        guard let target = lostSendResendTarget else { return false }
        let entry: SendOutboxEntry
        do {
            entry = try await sendOutbox.resendTargetLost(rpcId: rpcId, to: target)
        } catch {
            reportError("没能重发这条消息：\(Self.condensed(String(describing: error)))")
            await refreshQueuedSendCount()
            return false
        }
        if currentSessionID == target {
            let label = (entry.attachments ?? []).map { "[\($0.filename)]" }.joined(separator: " ")
            let rowID = "\(target):prompt:\(entry.rpcId)"
            var input = ChatItem(id: rowID, kind: .user, title: "You",
                                 text: [entry.text, label].filter { !$0.isEmpty }
                                    .joined(separator: "\n"))
            input.promptRequestID = entry.rpcId
            NativeTranscriptProjector.acceptInput(input, in: &items)
            markQueued(itemID: rowID, requestID: entry.rpcId)
        }
        appendStatus("Lost send resent by the user to the session on screen")
        await refreshQueuedSendCount()
        queuedPreparationPaused = false
        scheduleRecoveryQueueFlush()
        return true
    }

    /// The person tapped 「删除」 on a lost entry.
    func discardLostSend(rpcId: String) async {
        do {
            _ = try await sendOutbox.discardTargetLost(rpcId: rpcId)
        } catch {
            reportError("没能删除这条消息：\(Self.condensed(String(describing: error)))")
        }
        await refreshQueuedSendCount()
    }

    /// Puts back the page an outbox activation replaced with the target's
    /// cached tail. Only that preview: a preview the person opened stays.
    private func discardOutboxActivationPreview(_ id: String) {
        guard cachedPreview.previewSessionID == id else { return }
        discardCachedPreview()
    }

    func steer(_ text: String) async -> Bool {
        let guidance = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !guidance.isEmpty, canSteer, let harness, let sessionID else { return false }
        busy = true
        defer { busy = false }
        let (fingerprint, requestID) = Self.retryableRequest(
            operation: "steer", text: guidance, attachments: [],
            scope: backendID.storageScope, sessionID: sessionID)
        do {
            try await harness.send(.steer(text: guidance, requestID: requestID), to: sessionID)
            Self.completeRetryableRequest(fingerprint: fingerprint, requestID: requestID)
            var input = ChatItem(id: "\(sessionID):steer:\(requestID)", kind: .user,
                                 title: "You (steering)", text: guidance)
            input.promptRequestID = requestID
            NativeTranscriptProjector.acceptInput(input, in: &items)
            clearError()
            return true
        } catch {
            reportError("补充说明发送失败：\(Self.condensed(String(describing: error)))")
            return false
        }
    }

    /// Drops the permission/question cards without answering them.
    ///
    /// The runtime re-delivers pending approvals to every new connection, so a
    /// local dismiss loses nothing. It is what lets Stop and a session switch
    /// proceed while a card is on screen instead of being refused forever.
    func dismissPendingRequests() {
        pendingPermission = nil
        pendingQuestion = nil
    }

    /// Close the question seat without touching an unrelated approval card.
    /// The host waterfall is not cancelled (the remote has no client-side
    /// cancellation command); a re-delivery still reopens the card.
    func dismissQuestion() {
        pendingQuestion = nil
    }

    func cancelTurn() async {
        // The card belongs to the turn being stopped; leaving it on screen
        // locked the composer and every session switch afterwards.
        dismissPendingRequests()
        guard let harness, let sessionID else { return }
        // The cancel RPC has no transport timeout: a busy Worker (a heavy
        // bash step, a WebContent restart) can swallow its response and this
        // await would never return, leaving `turnRunning` and the stop
        // spinner locked forever. Bound it; the local fallback below always
        // ends the turn for the person who pressed stop.
        await withTaskGroup(of: Void.self) { group in
            group.addTask {
                do {
                    try await harness.send(.cancel, to: sessionID)
                } catch {
                    // A wedged Worker can also fail the cancel call itself.
                    await MainActor.run { self.appendStatus("取消请求发送失败：\(NativeLogRedaction.localizedError(error))") }
                }
            }
            group.addTask {
                try? await Task.sleep(for: .seconds(3))
            }
            await group.next()
            group.cancelAll()
        }
        clearError()
        // The pinned runtime journals turn/end on cancel in the normal case.
        // When the turn is already stalled (no session events at all) that
        // terminal never arrives, and the composer would stay locked; give it
        // a short window, then end the turn on this side and say so.
        let deadline = Date().addingTimeInterval(3)
        while turnRunning, Date() < deadline {
            try? await Task.sleep(for: .milliseconds(120))
        }
        guard turnRunning else { return }
        finishStreamingAssistant()
        flushStreamDraft(immediately: true)
        turnRunning = false
        resourceMeter.endTurn()
        syncIdleTimer()
        clearQueueLines()
        clearError()
        statusLine = "已停止（运行时未确认）"
        appendStatus("已停止（运行时未确认）。若之后没有响应，请在 ⋯ 菜单里停止主机再重新启动。")
    }

    /// DSH Remote only has a one-shot wire outcome. The always decision is
    /// remembered here and later requests for the same session + tool are
    /// auto-answered with allow-once; deny/allow-once clear it.
    private func presentPermission(_ permission: ChatPermission) {
        if let sessionID, let scope = permission.alwaysGrantKey,
           DSHApprovalMemory.isAllowed(sessionID: sessionID, scope: scope) {
            autoApprove(permission, sessionID: sessionID)
        } else {
            pendingPermission = permission
        }
    }

    private func autoApprove(_ permission: ChatPermission, sessionID: String) {
        guard let harness else {
            pendingPermission = permission
            return
        }
        Task { @MainActor [weak self] in
            do {
                try await harness.send(
                    .permissionResponse(requestID: permission.id, decision: .allowOnce),
                    to: sessionID)
                self?.appendStatus("Permission for \(permission.tool): always (this session)")
            } catch {
                self?.pendingPermission = permission
                self?.reportError("自动授权发送失败：\(Self.condensed(String(describing: error)))")
            }
        }
    }

    func respond(to permission: ChatPermission, decision: PermissionDecision) async {
        guard let harness, let sessionID else { return }
        if let scope = permission.alwaysGrantKey {
            switch decision {
            case .allowAlways:
                DSHApprovalMemory.remember(sessionID: sessionID, scope: scope)
            case .allowOnce, .deny:
                // Choosing once or deny must not leave an older always grant
                // behind; the next request asks again.
                DSHApprovalMemory.forget(sessionID: sessionID, scope: scope)
            }
        }
        let wire: PermissionDecision = decision == .deny ? .deny : .allowOnce
        do {
            try await harness.send(.permissionResponse(requestID: permission.id, decision: wire), to: sessionID)
            if pendingPermission?.id == permission.id { pendingPermission = nil }
            clearError()
            appendStatus("Permission for \(permission.tool): \(decision.rawValue)")
        } catch {
            reportError("权限回复发送失败：\(Self.condensed(String(describing: error)))")
        }
    }

    func respondToQuestion(answer: String) async {
        guard let question = pendingQuestion, let harness, let sessionID else { return }
        do {
            try await harness.send(.questionResponse(requestID: question.requestID, answer: answer), to: sessionID)
            if pendingQuestion?.requestID == question.requestID { pendingQuestion = nil }
            clearError()
            appendStatus("Answered the agent's question")
        } catch {
            reportError("问题回复发送失败：\(Self.condensed(String(describing: error)))")
        }
    }

    private struct SessionHistory {
        var items: [ChatItem]
        var after: UInt64?
        var turnRunning: Bool
        var hasMore: Bool
        var beforeSeq: Int?
        var throughSeq: Int?
        var turnFacts: SessionTurnFacts
        var inputReceipts: [String: Int]
        /// Draft rows this load found settled or covered by durable text. Rows
        /// that merely stay visible are kept on disk for the next reload.
        var consumedDraftItemIDs: [String] = []
    }

    /// All layout-bearing composer values from one session projection snapshot.
    /// The switch computes this as one value off the main actor and commits it
    /// with the transcript, so stats/todos/plan cannot arrive in separate
    /// frames after the page has changed.
    private struct SessionProjectionSnapshot {
        var values: JSONValue?
        var stats: NativeSessionStats?
        var usage: NativeTokenUsage?
        var pressure: NativeContextPressure?
        var breakdown: NativeContextBreakdown?
    }

    /// Reads DSH's durable event log directly so user prompts, which are not
    /// projected by AgentHarness.events, appear in their original position.
    /// The wire reads live in ProbeKit's `SessionHistoryReader` (follow
    /// snapshot + page backfill -> raw records); only the App-specific
    /// compaction folding stays here.
    private func loadSessionHistory(sessionID: String,
                                   transport: any DSHRemoteTransport,
                                   requireRunningState: Bool = false,
                                   pendingInputs: [ChatItem] = []) async throws -> SessionHistory {
        let snapshot = try await SessionHistoryReader.load(
            sessionID: sessionID, transport: transport,
            requireRunningState: requireRunningState, pendingInputs: pendingInputs)
        for diagnostic in snapshot.diagnostics { Self.appendDiagnostic(diagnostic) }
        // The wire read is async already; projecting up to 60 durable messages
        // into ChatItems is synchronous. Do it off the main actor so a switch
        // never stalls the tap frame, and let the caller commit the finished
        // transcript with the projection/goal snapshot in one update.
        let records = snapshot.records
        let after = snapshot.after
        let turnRunning = snapshot.running ?? snapshot.inferredTurnRunning
        let hasMore = snapshot.hasMore
        let beforeSeq = snapshot.beforeSeq
        let throughSeq = snapshot.throughSeq
        let turnFacts = snapshot.turnFacts
        let inputReceipts = snapshot.inputReceipts
        let backend = backendID
        // Read before leaving the main actor. This is the seq of the snapshot
        // that was restored for a cold paint or a preview, not a new scan.
        let snapshotLastSeq = cachedSnapshotLastSeq[sessionID]
        let history = await Task.detached(priority: .userInitiated) {
            // The draft is tiny and its decoder belongs with the projection: a
            // corrupt or foreign file is ignored, never fatal.
            let drafts = NativeStreamDraftStore.shared.load(backend: backend,
                                                           sessionID: sessionID)?.items ?? []
            return Self.projectHistory(records: records,
                                       sessionID: sessionID,
                                       after: after,
                                       turnRunning: turnRunning,
                                       hasMore: hasMore,
                                       beforeSeq: beforeSeq,
                                       throughSeq: throughSeq,
                                       turnFacts: turnFacts,
                                       inputReceipts: inputReceipts,
                                       drafts: drafts,
                                       snapshotLastSeq: snapshotLastSeq)
        }.value
        if !history.consumedDraftItemIDs.isEmpty {
            // Only a normal settlement or durable text that covers the draft
            // removes it. A row that was shown stays in the file so a second
            // kill still repaints it.
            streamDraftTracker.remove(itemIDs: history.consumedDraftItemIDs)
            NativeStreamDraftStore.shared.consume(backend: backend,
                                                  sessionID: sessionID,
                                                  itemIDs: history.consumedDraftItemIDs)
        }
        return history
    }

    /// One detached projection of a loaded history page. It is `nonisolated`
    /// so a switch never builds items on the main actor.
    private nonisolated static func projectHistory(records: [JSONValue],
                                                    sessionID: String,
                                                    after: UInt64?,
                                                    turnRunning: Bool,
                                                    hasMore: Bool,
                                                    beforeSeq: Int?,
                                                    throughSeq: Int?,
                                                    turnFacts: SessionTurnFacts,
                                                    inputReceipts: [String: Int],
                                                    drafts: [NativeStreamDraftItem],
                                                    snapshotLastSeq: UInt64?) -> SessionHistory {
        let projected = transcriptItems(from: records, sessionID: sessionID)
        // Interrupted-stream drafts are inserted only after the durable
        // projection, so the settled text is always the authority. The policy
        // keeps every row that is still needed; only genuine replacements are
        // consumed.
        let draftResolution = NativeStreamDraftPolicy.resolve(
            drafts: drafts,
            history: projected,
            turnEndReasons: turnFacts.endReasons,
            engineReportsRunningTurn: turnRunning,
            sessionID: sessionID)
        // Exactly one evidence line per history load, built off the main actor
        // from values this load already read. `appendRaw` only queues; it does
        // not touch the file or the main actor.
        let activeTurn = turnRunning ? turnFacts.starts.keys.max() : nil
        ChatStatusLogWriter.shared.appendRaw(NativeStreamDraftEvidence.evidenceLine(
            sessionID: sessionID,
            dshLastSeq: throughSeq,
            snapshotLastSeq: snapshotLastSeq,
            drafts: drafts,
            resolution: draftResolution,
            activeTurn: activeTurn))
        return SessionHistory(items: draftResolution.items,
                              after: after,
                              turnRunning: turnRunning,
                              hasMore: hasMore,
                              beforeSeq: beforeSeq,
                              throughSeq: throughSeq,
                              turnFacts: turnFacts,
                              inputReceipts: inputReceipts,
                              consumedDraftItemIDs: draftResolution.consumedItemIDs)
    }

    /// Loads one older message-aligned page and prepends unseen durable events.
    /// The existing tail remains untouched so the view can preserve its anchor.
    func loadEarlierTranscript() async {
        guard transcriptHasMore, let throughSeq = transcriptThroughSeq,
              let beforeSeq = transcriptBeforeSeq else { return }
        if let viewedSessionID, viewedSessionID != sessionID {
            await loadEarlierViewedSessionPage(sessionID: viewedSessionID,
                                               beforeSeq: beforeSeq)
            return
        }
        guard let sessionID else { return }
        do {
            let transport = try await transportForManagement()
            let page = try await transport.call("session/page", args: .object(["request": .object([
                "address": .object(["kind": .string("session"), "sessionId": .string(sessionID)]),
                "throughSeq": .number(Double(throughSeq)),
                "beforeSeq": .number(Double(beforeSeq)),
                "maxMessages": .number(60),
            ])]))
            guard self.sessionID == sessionID else { return }
            let events = (page["records"]?.arrayValue ?? []).compactMap { $0["event"] }
            guard let nextBeforeSeq = events.compactMap({ $0["seq"]?.intValue }).min(),
                  nextBeforeSeq < beforeSeq else {
                transcriptHasMore = false
                transcriptError = "The DSH history page did not advance before seq \(beforeSeq)."
                return
            }
            let existingIDs = Set(items.map(\.id))
            let older = Self.transcriptItems(from: events, sessionID: sessionID)
                .filter { !existingIDs.contains($0.id) }
            let facts = SessionHistoryReader.turnFacts(in: events)
            turnStartTimes.merge(facts.starts) { _, new in new }
            turnEndReasons.merge(facts.endReasons) { _, new in new }
            turnEndTimes.merge(facts.ends) { _, new in new }
            flushStreamingText()
            items = older + items
            transcriptBeforeSeq = nextBeforeSeq
            transcriptHasMore = page["hasMore"]?.boolValue ?? false
            transcriptError = nil
        } catch {
            guard self.sessionID == sessionID else { return }
            transcriptError = error.localizedDescription
        }
    }

    /// Pages a viewed (not engine-active) session through the existing
    /// `session/page` RPC. On failure it falls back to the read-only file page
    /// so paging never becomes an error while browsing during a running turn.
    private func loadEarlierViewedSessionPage(sessionID viewed: String,
                                              beforeSeq: Int) async {
        guard let throughSeq = transcriptThroughSeq else { return }
        do {
            let transport = try await transportForManagement()
            let page = try await transport.call("session/page", args: .object([
                "request": .object([
                    "address": .object([
                        "kind": .string("session"), "sessionId": .string(viewed),
                    ]),
                    "throughSeq": .number(Double(throughSeq)),
                    "beforeSeq": .number(Double(beforeSeq)),
                    "maxMessages": .number(60),
                ]),
            ]))
            guard viewedSessionID == viewed else { return }
            let events = (page["records"]?.arrayValue ?? []).compactMap { $0["event"] }
            guard let nextBeforeSeq = events.compactMap({ $0["seq"]?.intValue }).min(),
                  nextBeforeSeq < beforeSeq else {
                transcriptHasMore = false
                return
            }
            let existing = Set(items.map(\.id))
            let older = Self.transcriptItems(from: events, sessionID: viewed)
                .filter { !existing.contains($0.id) }
            flushStreamingText()
            items = older + items
            transcriptBeforeSeq = nextBeforeSeq
            transcriptHasMore = page["hasMore"]?.boolValue ?? false
            transcriptError = nil
        } catch {
            await loadEarlierProjectedPage(sessionID: viewed, beforeSeq: beforeSeq)
        }
    }

    /// Pages a projected copy backwards off-main. The page ids match the
    /// durable projector's ids, so a later engine sync can deduplicate without
    /// reviving a row the engine did not send.
    private func loadEarlierProjectedPage(sessionID: String, beforeSeq: Int) async {
        let root = materializedHome.appendingPathComponent("sessions", isDirectory: true)
        let page = await Task.detached(priority: .userInitiated) {
            SessionProjectionReader(sessionsRoot: root)
                .page(sessionID: sessionID, beforeSeq: beforeSeq)
        }.value
        guard let page, self.viewedSessionID == sessionID else { return }
        let existing = Set(items.map(\.id))
        let older = page.items.filter { !existing.contains($0.id) }
        if older.isEmpty, page.beforeSeq == nil {
            transcriptHasMore = false
            return
        }
        flushStreamingText()
        items = older + items
        transcriptBeforeSeq = page.beforeSeq ?? beforeSeq
        transcriptHasMore = page.hasMore
        transcriptError = nil
    }

    private func currentJournalCursor(sessionID: String,
                                      transport: any DSHRemoteTransport) async throws -> Int {
        try await SessionHistoryReader.followCursor(sessionID: sessionID, transport: transport)
    }

    private func scheduleTrajectoryRefresh(sessionID: String) {
        trajectoryRefreshTask?.cancel()
        trajectoryRefreshTask = Task { [weak self] in
            try? await Task.sleep(for: .milliseconds(500))
            guard !Task.isCancelled, let self, self.sessionID == sessionID else { return }
            await self.refreshTrajectory()
        }
    }

    private static func trajectoryEntries(from events: [JSONValue],
                                          sessionID: String) -> [NativeTrajectoryEntry] {
        events.compactMap { event in
            guard let seq = event["seq"]?.intValue,
                  let eventType = event["type"]?.stringValue,
                  !eventType.hasSuffix(".status"), eventType != "host/status" else { return nil }
            let data = event["data"] ?? .null
            let category: NativeTrajectoryEntry.Category
            switch eventType {
            case "system/message": category = .systemPrompt
            case "user/message": category = .userMessage
            case "agent/steering/message": category = .steeringMessage
            case "developer/message": category = .developerMessage
            case "assistant/message": category = .assistantMessage
            case "tool/call": category = .toolCall
            case "tool/result": category = .toolResult
            case "turn/start", "turn/end", "step/start", "step/end", "assistant/attempt",
                 "llm/retry", "request/header", "agent/inbox/spliced": category = .requestBoundary
            case _ where eventType.hasPrefix("compaction/"): category = .compaction
            case "command/run", "command/done": category = .command
            case "session/start", "session/end", "session/close": category = .sessionBoundary
            default: category = .otherBusiness
            }
            let preview: String
            switch category {
            case .systemPrompt, .userMessage, .steeringMessage: preview = contentText(data["content"])
            case .developerMessage: preview = contentText(data["message"]?["content"])
            case .assistantMessage: preview = contentText(data["message"]?["content"])
            case .toolCall:
                preview = "\(data["name"]?.stringValue ?? "tool") · \(render(data["arguments"] ?? .null))"
            case .toolResult:
                let message = data["message"] ?? .null
                preview = contentText(message["content"]).isEmpty
                    ? (data["error"]?["reason"]?.stringValue ?? render(data))
                    : contentText(message["content"])
            case .command:
                preview = [data["name"]?.stringValue, data["args"]?.stringValue,
                           data["text"]?.stringValue].compactMap { $0 }.joined(separator: " · ")
            default: preview = render(data)
            }
            let date = event["time"]?.numberValue.map { Date(timeIntervalSince1970: $0 / 1000) } ?? .distantPast
            return NativeTrajectoryEntry(id: "\(sessionID):\(seq)", sessionID: sessionID,
                                         seq: seq, timestamp: date, eventType: eventType,
                                         category: category, preview: String(preview.prefix(1_200)), payload: event)
        }.sorted { $0.seq < $1.seq }
    }

    private nonisolated static func transcriptItems(from records: [JSONValue], sessionID: String) -> [ChatItem] {
        let markers = compactionMarkers(in: records, sessionID: sessionID)
        guard !markers.isEmpty else {
            return NativeTranscriptProjector.items(from: records, sessionID: sessionID)
        }
        let projector = NativeTranscriptProjector.items(from: records, sessionID: sessionID)
        // Replace the projector's context row for a checkpoint with its
        // 上下文已压缩 marker, in place, so the marker keeps the checkpoint's
        // position in the transcript.
        var output: [ChatItem] = []
        output.reserveCapacity(projector.count + 1)
        var emitted = Set<Int>()
        for item in projector {
            if let seq = transcriptSeq(of: item.id, sessionID: sessionID),
               let marker = markers[seq], !emitted.contains(seq) {
                emitted.insert(seq)
                output.append(marker)
                continue
            }
            output.append(item)
        }
        // The projector drops a replacement whose content has no text; its
        // marker still belongs at that seq, so merge the leftovers by order.
        let missing = markers.keys.filter { !emitted.contains($0) }.sorted()
        guard !missing.isEmpty else { return output }
        var pending = missing.compactMap { markers[$0] }
        var merged: [ChatItem] = []
        for item in output {
            let seq = transcriptSeq(of: item.id, sessionID: sessionID) ?? Int.max
            while let marker = pending.first {
                guard let markerSeq = transcriptSeq(of: marker.id, sessionID: sessionID),
                      markerSeq <= seq else { break }
                merged.append(marker)
                pending.removeFirst()
            }
            merged.append(item)
        }
        merged.append(contentsOf: pending)
        return merged
    }

    /// Seq carried by a projected item id (`<sessionID>:<seq>` or
    /// `<sessionID>:<seq>:block-N`).
    private nonisolated static func transcriptSeq(of id: String, sessionID: String) -> Int? {
        let prefix = "\(sessionID):"
        guard id.hasPrefix(prefix) else { return nil }
        let rest = id.dropFirst(prefix.count)
        let digits = rest.prefix { $0.isNumber }
        return digits.isEmpty ? nil : Int(digits)
    }

    /// One durable compaction (start → summary → end → replacement
    /// `user/message`) folded into the single official marker row.
    ///
    /// Official derives the row from the replacement checkpoint and cites the
    /// summary record for its counts (`ui-chat/src/client/conversation-nodes/command.ts`).
    /// The generic projector instead emits 上下文已整理 per lifecycle event and
    /// shows the replacement as injected context, which is neither one row nor
    /// the truth; this fold replaces it. Keyed by the checkpoint's seq.
    private nonisolated static func compactionMarkers(in records: [JSONValue], sessionID: String) -> [Int: ChatItem] {
        struct SummaryFacts {
            var summary: String?
            var itemCount: Int?
            var tokenCount: Int?
        }
        var factsByCompaction: [String: SummaryFacts] = [:]
        var commandText: [String: String] = [:]
        var checkpoints: [(seq: Int, data: JSONValue, time: Date?)] = []

        for record in records {
            guard let seq = record["seq"]?.intValue, let type = record["type"]?.stringValue else { continue }
            let data = record["data"] ?? .null
            switch type {
            case "compaction/summary":
                guard let id = data["compactionId"]?.stringValue else { continue }
                let summary = (data["summary"]?.arrayValue ?? []).compactMap { block -> String? in
                    guard block["type"]?.stringValue == "text" else { return nil }
                    return block["text"]?.stringValue
                }.joined()
                let seqs = data["shadowedSeqs"]?.arrayValue?.compactMap(\.intValue)
                factsByCompaction[id] = SummaryFacts(
                    summary: summary.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? nil : summary,
                    itemCount: seqs?.isEmpty == false ? seqs?.count : nil,
                    tokenCount: data["shadowedTokenCount"]?.intValue)
            case "command/done":
                guard let id = data["commandId"]?.stringValue,
                      let text = data["text"]?.stringValue else { continue }
                commandText[id] = text
            case "user/message":
                guard data["source"]?["kind"]?.stringValue == "compact-checkpoint" else { continue }
                checkpoints.append((seq: seq, data: data,
                                    time: record["time"]?.numberValue.map {
                                        Date(timeIntervalSince1970: $0 / 1_000)
                                    }))
            default:
                break
            }
        }
        guard !checkpoints.isEmpty else { return [:] }

        var markers: [Int: ChatItem] = [:]
        for checkpoint in checkpoints {
            let source = checkpoint.data["source"] ?? .null
            let compactionID = source["compactionId"]?.stringValue ?? ""
            let facts = factsByCompaction[compactionID] ?? SummaryFacts()
            let line = NativeCompaction.summaryLine(for: .init(
                itemCount: facts.itemCount,
                tokenCount: facts.tokenCount,
                summary: facts.summary,
                commandText: source["sourceCommandId"]?.stringValue.flatMap { commandText[$0] }))
            var marker = ChatItem(id: "\(sessionID):\(checkpoint.seq)", kind: .systemEvent,
                                  title: NativeCompaction.title, text: line)
            marker.timestamp = checkpoint.time
            marker.turn = checkpoint.data["turn"]?.intValue
            marker.step = checkpoint.data["step"]?.intValue
            marker.sourceKind = "compaction"
            marker.sourceSummary = facts.summary
            markers[checkpoint.seq] = marker
        }
        return markers
    }

    private static func contentText(_ content: JSONValue?) -> String {
        (content?.arrayValue ?? []).compactMap { block -> String? in
            switch block["type"]?.stringValue {
            case "text": return block["text"]?.stringValue
            case "image": return "[图片]"
            default: return nil
            }
        }.joined()
    }

    /// PC foreground return: after the relay reconnects, reopen the follow
    /// stream from the last delivered seq so events missed while suspended are
    /// filled in (contract §10 "stream recovery"). The phone backend keeps its
    /// existing park/resume path.
    func foregroundResumedForPC() async {
        guard pcRuntime != nil, let sessionID else { return }
        let resolved: any AgentHarness
        if let harness {
            resolved = harness
        } else if let created = try? await workspaceBackend.harness() {
            harness = created
            resolved = created
        } else {
            return
        }
        startPump(harness: resolved, sessionID: sessionID, after: lastSeq)
    }

    private func startPump(harness: any AgentHarness, sessionID: String, after initialSeq: UInt64? = nil) {
        pumpTask?.cancel()
        eventStreamRecovering = false
        pumpTask = Task { [weak self] in
            await ChatEventPump.run(
                after: initialSeq,
                isCurrent: { self?.sessionID == sessionID },
                events: { harness.events(sessionID: sessionID, after: $0) },
                synchronize: { [weak self] in
                    guard let self else { throw CancellationError() }
                    Self.persistStatus("latency client-observed phase=stream-resync-start")
                    return try await self.synchronizeInterruptedSession(sessionID: sessionID)
                },
                handle: { [weak self] event in
                    self?.handle(event)
                    if event.seq != nil { self?.scheduleTrajectoryRefresh(sessionID: sessionID) }
                },
                interrupted: { [weak self] error in
                    guard let self else { return }
                    self.eventStreamRecovering = true
                    self.statusLine = "事件流中断，正在重新同步会话"
                    self.appendStatus("Event stream interrupted; resynchronizing (len=\(error.localizedDescription.count))")
                },
                recovered: { [weak self] in
                    guard let self else { return }
                    self.eventStreamRecovering = false
                    Self.persistStatus("latency client-observed phase=stream-resync-completed")
                    self.statusLine = self.turnRunning ? "会话已同步，任务仍在运行" : "会话已同步，任务已结束"
                })
        }
    }

    private func synchronizeInterruptedSession(sessionID: String) async throws -> UInt64? {
        let transport = try await transportForManagement()
        let history = try await loadSessionHistory(sessionID: sessionID, transport: transport,
                                                   requireRunningState: true, pendingInputs: items)
        try Task.checkCancellation()
        guard self.sessionID == sessionID else { throw CancellationError() }
        // While another session's projection is painted, resync the active
        // session's facts without replacing the visible rows.
        if let viewed = viewedSessionID, viewed != sessionID {
            turnRunning = history.turnRunning
            turnStartTimes = history.turnFacts.starts
            turnEndReasons = history.turnFacts.endReasons
            turnEndTimes = history.turnFacts.ends
            lastSeq = history.after
            return history.after
        }
        flushStreamingText()
        streamDraftTracker.clearAll()
        MainThreadHangMonitor.mark("historyRestore.start")
        var restored = NativeTranscriptProjector.restoring(
            history.items, preservingInputsFrom: items,
            inputReceipts: history.inputReceipts)
        MainThreadHangMonitor.mark("historyRestore.end")
        // Settle the restored rows before the adoption is painted or parked:
        // the post-replacement pass used to mutate `items` in place.
        if !history.turnRunning { Self.settleRestoredRows(&restored) }
        turnStartTimes = history.turnFacts.starts
        turnEndReasons = history.turnFacts.endReasons
        turnEndTimes = history.turnFacts.ends
        lastSeq = history.after
        turnRunning = history.turnRunning
        activeTurn = history.turnRunning ? history.turnFacts.starts.keys.max() : nil
        activeStep = nil
        activeTurnStartedAt = activeTurn.flatMap { history.turnFacts.starts[$0] }
        if !history.turnRunning {
            clearQueueLines()
            pendingQuestion = nil
            pendingPermission = nil
        }
        syncIdleTimer()
        // A parked adoption is committed whole on the next `.active`; the pump
        // follows `lastSeq` immediately, so no event is lost meanwhile.
        adoptTranscript(rows: restored, hasMore: history.hasMore,
                        beforeSeq: history.beforeSeq, throughSeq: history.throughSeq,
                        hidesCachedTranscript: true)
        scheduleNativeMetricsRefresh()
        if !turnRunning, !botTurnsRunning, keepingAlive {
            Task { await self.finishBackgroundKeepAlive() }
        }
        return history.after
    }

    private var latencyFirstEvents = Set<String>()
    private static let latencyFormatter = ISO8601DateFormatter()

    /// Receipt times at the native client, not upstream model timings. Source
    /// event time and sequence let a diagnostic distinguish replay from delay.
    private func recordLatency(_ phase: String, event: HarnessEvent, once: Bool = false) {
        if once && !latencyFirstEvents.insert(phase).inserted { return }
        Self.persistStatus("latency client-observed phase=\(phase) turn=\(activeTurn.map(String.init) ?? "none") seq=\(event.seq.map(String.init) ?? "none") source_time=\(Self.latencyFormatter.string(from: event.time)) uptime_ms=\(Int(ProcessInfo.processInfo.systemUptime * 1000))")
    }

    /// Reduced event handling while a read-only projection of a different
    /// session is painted. The active turn's durable/engine facts keep moving
    /// so activation and the outbox are correct, but the visible projected rows
    /// are not touched. The active transcript is reloaded from the engine when
    /// the person returns to it.
    private func handle(eventWhileViewingAnotherSession event: HarnessEvent) {
        switch event.kind {
        case .userMessage:
            observeOutboxUserMessage(event)
        case .turnStarted(let turnID):
            let turnNumber = Int(turnID) ?? activeTurn ?? 0
            activeTurn = turnNumber
            activeTurnStartedAt = event.time
            turnStartTimes[turnNumber] = event.time
            turnBoundaryRevision += 1
            turnRunning = true
        case .turnEnded(let turnID, let reason):
            turnRunning = false
            activeTurnStartedAt = nil
            turnBoundaryRevision += 1
            let finishedTurn = Int(turnID) ?? activeTurn ?? 0
            turnEndReasons[finishedTurn] = event.rawTurnEndKind ?? Self.rawTurnEndKind(reason)
            turnEndTimes[finishedTurn] = event.time
            if outboxNeedsDrain { scheduleRecoveryQueueFlush() }
            // A turn end is the terminal evidence a linked admission waits for.
            if pcRuntime == nil { scheduleExternalAdmissionPass() }
            // §10.3.5: the DSH schedule may have moved during the turn.
            Task { @MainActor [weak self] in await self?.refreshDshScheduleMirror() }
            if keepingAlive, !botTurnsRunning {
                Task { await self.finishBackgroundKeepAlive() }
            }
        case .permissionRequested(let request):
            presentPermission(ChatPermission(id: request.requestID, tool: request.tool,
                                             summary: request.summary,
                                             arguments: recentToolArguments[request.tool] ?? [:]))
        case .questionRequested(let question):
            pendingQuestion = question
        case .exited:
            turnRunning = false
        default:
            break
        }
        syncIdleTimer()
    }

    /// The authoritative `source.rpcId` is the only durable marker for a queued
    /// send (P06/W1-C); a local accepted acknowledgement is not enough.
    private func observeOutboxUserMessage(_ event: HarnessEvent) {
        guard let rpcId = event.userMessageData?["source"]?["rpcId"]?.stringValue else {
            return
        }
        Task { @MainActor [weak self] in
            guard let self else { return }
            _ = try? await self.sendOutbox.observeAuthoritativeUserMessage(rpcId: rpcId)
            await self.refreshQueuedSendCount()
        }
    }

    private func handle(_ event: HarnessEvent) {
        eventsHandled += 1
        // A projection of another session is on screen while the engine keeps
        // running its own session. Consume the engine's events so the turn and
        // the outbox stay correct, but never let them mutate the viewed rows.
        if let viewed = viewedSessionID, let active = sessionID, viewed != active {
            handle(eventWhileViewingAnotherSession: event)
            return
        }
        // This event mutates (or coalesces text that will mutate) the painted
        // transcript. While a history adoption is parked behind a hidden
        // scene, it supersedes the parked snapshot: see
        // `adoptDeferredTranscriptIfForeground`.
        transcriptGate.noteRowsMayHaveChanged()
        // Deltas are coalesced; every other event is an ordering boundary and
        // sees the transcript with the pending text already applied.
        switch event.kind {
        case .assistantDelta, .reasoningDelta:
            break
        default:
            flushStreamingText()
        }
        // A queued message only needs its dispatch label until the turn shows
        // any activity. Assistant text is not the only first output: a turn
        // that starts with a tool call used to keep 发送中… forever.
        if case .turnStarted = event.kind {
            // Promoted to 发送中… by the turnStarted branch below.
        } else {
            clearSendingLabels()
        }
        switch event.kind {
        case .reasoningDelta(let text):
            recordLatency("first-reasoning", event: event, once: true)
            clearSendingLabels()
            if let index = items.indices.last, items[index].kind == .reasoning,
               items[index].streaming {
                streamAccumulator.append(text, to: items[index].id)
                scheduleStreamingFlush()
            } else {
                finishStreamingReasoning()
                var item = ChatItem(id: eventItemID(event), kind: .reasoning,
                                    title: "思考", text: "", streaming: true)
                item.timestamp = event.time
                item.turn = activeTurn
                item.step = activeStep
                items.append(item)
                streamDraftTracker.begin(itemID: item.id, kind: .reasoning,
                                         turn: item.turn, step: item.step)
                streamAccumulator.append(text, to: item.id)
                scheduleStreamingFlush()
            }
        case .assistantDelta(let text):
            recordLatency("first-assistant", event: event, once: true)
            clearSendingLabels()
            if let index = items.indices.last, items[index].kind == .assistant, items[index].streaming {
                streamAccumulator.append(text, to: items[index].id)
                scheduleStreamingFlush()
            } else {
                // Closing reasoning is a transition, not a per-token action:
                // it drains the shared accumulator, so calling it above the
                // fast path publishes the preceding assistant token early.
                finishStreamingReasoning()
                var item = ChatItem(id: eventItemID(event), kind: .assistant,
                                    title: "Assistant", text: "", streaming: true)
                item.timestamp = event.time
                item.turn = activeTurn
                item.step = activeStep
                items.append(item)
                streamDraftTracker.begin(itemID: item.id, kind: .assistant,
                                         turn: item.turn, step: item.step)
                streamAccumulator.append(text, to: item.id)
                scheduleStreamingFlush()
            }
        case .assistantMessage(let text):
            recordLatency("assistant-message", event: event)
            clearSendingLabels()
            finishStreamingReasoning()
            if let index = items.indices.last, items[index].kind == .assistant, items[index].streaming {
                if !text.isEmpty { items[index].text = text }
                items[index].streaming = false
                items[index].bumpRenderRevision()
            } else if !text.isEmpty {
                var item = ChatItem(id: eventItemID(event), kind: .assistant, title: "Assistant", text: text)
                item.timestamp = event.time
                item.turn = activeTurn
                item.step = activeStep
                items.append(item)
            }
            // The durable message wins over every draft at this position, and
            // it also settles the reasoning blocks that arrived in the same
            // step. Only the settled text remains.
            streamDraftTracker.clear(kind: .reasoning, turn: activeTurn)
            streamDraftTracker.clear(kind: .assistant, turn: activeTurn)
            removeInterruptedDraftRows(turn: activeTurn)
            clearStreamDraft()
            scheduleNativeMetricsRefresh()
        case .userMessage(let text, let source):
            if let sessionID {
                NativeTranscriptProjector.acknowledgeInput(event, sessionID: sessionID, in: &items,
                                                           openTurn: turnRunning ? activeTurn : nil)
            }
            // The authoritative `source.rpcId` is the only durable marker for a
            // queued send (P06/W1-C); a local accepted acknowledgement is not
            // enough to delete the outbox file.
            observeOutboxUserMessage(event)
            // Human prompts are already appended optimistically by the
            // composer. Every non-human producer (subagent-settled, goal,
            // schedule, tool-jobs, webhook, plugin) must still surface; it is
            // rendered as a turn-trigger/context row, never as a user bubble.
            // A compaction's replacement message is not input at all: the
            // 上下文已压缩 marker above already represents it (official hides
            // the checkpoint row).
            guard source != "user", source != "compact-checkpoint", !text.isEmpty else { break }
            appendIncoming(text: text, source: source, event: event)
        case .inboxSpliced(let messages):
            inboxSplicedRevision += 1
            // One splice can carry several admitted messages. Keep their order
            // and give each a stable id suffix; human steering is already in
            // the local transcript, so only non-human producers are added here.
            for (index, message) in messages.enumerated()
            where message.source != "user" && message.source != "compact-checkpoint"
                && !message.text.isEmpty {
                appendIncoming(text: message.text, source: message.source,
                               event: event, idSuffix: "inbox-\(index)")
            }
        case .toolCall(let callID, let name, let arguments):
            recordLatency("tool-start:\(callID)", event: event)
            finishStreamingAssistant()
            finishStreamingReasoning()
            recentToolArguments[name] = Self.flattenedArguments(arguments)
            var item = ChatItem(id: eventItemID(event), kind: .toolCall,
                                title: "Tool call: \(name)", text: Self.render(arguments))
            item.timestamp = event.time
            item.turn = activeTurn
            item.step = activeStep
            item.callID = callID
            item.toolName = name
            item.arguments = arguments
            item.argumentsRaw = nativeJSON(arguments)
            item.toolState = .running
            items.append(item)
        case .toolResult(let callID, let isError, let summary):
            recordLatency("tool-result:\(callID)", event: event)
            let detail = event.toolResultDetail?.text ?? summary
            let state: NativeToolState = isError
                ? (event.toolResultErrorCode == "interrupted" ? .stopped : .error)
                : .ok
            if let index = items.indices.last(where: { items[$0].callID == callID && items[$0].kind == .toolCall }) {
                items[index].toolOutput = detail
                items[index].toolMetadata = event.toolResultMeta
                items[index].toolErrorCode = event.toolResultErrorCode
                items[index].toolState = state
                items[index].bumpRenderRevision()
            } else {
                var item = ChatItem(id: eventItemID(event), kind: .toolResult(isError: isError),
                                    title: isError ? "Tool error" : "Tool result", text: detail)
                item.timestamp = event.time
                item.turn = activeTurn
                item.step = activeStep
                item.callID = callID
                item.toolOutput = detail
                item.toolMetadata = event.toolResultMeta
                item.toolErrorCode = event.toolResultErrorCode
                item.toolState = state
                items.append(item)
            }
            scheduleNativeMetricsRefresh()
            refreshFiles(debounced: true)
        case .permissionRequested(let request):
            presentPermission(ChatPermission(id: request.requestID, tool: request.tool,
                                             summary: request.summary,
                                             arguments: recentToolArguments[request.tool] ?? [:]))
        case .questionRequested(let question):
            pendingQuestion = question
            appendStatus("The agent asks: len=\(question.prompt.count)")
        case .turnStarted(let turnID):
            let turnNumber = Int(turnID) ?? activeTurn ?? 0
            activeTurn = turnNumber
            latencyFirstEvents.removeAll()
            recordLatency("turn-start", event: event)
            activeStep = nil
            activeTurnStartedAt = event.time
            turnStartTimes[turnNumber] = event.time
            promoteQueuedToSending()
            turnBoundaryRevision += 1
            turnRunning = true
            // The meter samples the phone host's budgets/WAL; a PC session is
            // remote and has no host to attach, so never start the loop here.
            if pcRuntime == nil { resourceMeter.beginTurn() }
            syncIdleTimer()
            statusLine = "Turn running…"
        case .turnEnded(let turnID, let reason):
            recordLatency("turn-end", event: event)
            finishStreamingAssistant()
            finishStreamingReasoning()
            clearSendingLabels()
            turnRunning = false
            resourceMeter.endTurn()
            turnBoundaryRevision += 1
            activeTurnStartedAt = nil
            let finishedTurn = Int(turnID) ?? activeTurn ?? 0
            let rawEndKind = event.rawTurnEndKind ?? Self.rawTurnEndKind(reason)
            turnEndReasons[finishedTurn] = rawEndKind
            turnEndTimes[finishedTurn] = event.time
            // A normal ending means DSH settled the step (or the assistant
            // message already did). An interrupted/failed/cancelled ending is
            // exactly the case where the durable text is absent, so the draft
            // is kept and flushed before the process can be killed.
            if NativeStreamDraftPolicy.isNormalTurnEnd(rawEndKind) {
                streamDraftTracker.clear(turn: finishedTurn)
                removeInterruptedDraftRows(turn: finishedTurn)
                clearStreamDraft()
            } else {
                flushStreamDraft(immediately: true)
            }
            syncIdleTimer()
            statusLine = "Turn ended: \(Self.describe(reason))"
            if case .failed = reason {
                for index in items.indices where items[index].turn == Int(turnID) && items[index].toolState == .running {
                    items[index].toolState = .stopped
                    items[index].bumpRenderRevision()
                }
            }
            if case .cancelled = reason {
                for index in items.indices where items[index].turn == Int(turnID) && items[index].toolState == .running {
                    items[index].toolState = .stopped
                    items[index].bumpRenderRevision()
                }
            }
            scheduleNativeMetricsRefresh()
            persistTranscriptSnapshot()
            if case .failed(let message) = reason {
                reportError(Self.userFacingFailure(message))
                failedPrompt = lastPrompt
                failedItemID = items.last(where: { if case .user = $0.kind { return true }; return false })?.id
                // 失败和「发送中…」互斥:同一条下面只留失败那行。
                if let id = failedItemID { clearQueueLine(itemID: id) }
            } else {
                // A finished turn has no queued or dispatching message left;
                // "已并入当前任务" used to stay under the message forever.
                clearQueueLines()
                if case .budgetExhausted(let message) = reason {
                    appendStatus("Turn ended: budget exhausted \(NativeLogRedaction.value(message))")
                } else {
                    appendStatus("Turn ended: \(Self.describe(reason))")
                }
            }
            refreshFiles()
            Task { await self.refreshGoal() }
            if outboxNeedsDrain { scheduleRecoveryQueueFlush() }
            // A turn end is the terminal evidence a linked admission waits for.
            if pcRuntime == nil { scheduleExternalAdmissionPass() }
            // §10.3.5: the DSH schedule may have moved during the turn.
            Task { @MainActor [weak self] in await self?.refreshDshScheduleMirror() }
            if keepingAlive, !botTurnsRunning { Task { await self.finishBackgroundKeepAlive() } }
        case .progress(let phase, let step, let total):
            if phase == "step" { activeStep = step }
            statusLine = "\(phase) step \(step)\(total.map { " of \($0)" } ?? "")"
            if phase == "step" { modelRequests += 1 }
        case .compaction(let summary):
            // Official renders one marker per compaction. The live stream only
            // carries the summary text (counts arrive with the journal record,
            // see `transcriptItems`), so the collapsed line is the summary the
            // event already delivered; the checkpoint `user/message` that
            // follows is suppressed in the `.userMessage` branch.
            var item = ChatItem(id: eventItemID(event), kind: .systemEvent,
                                title: NativeCompaction.title,
                                text: NativeCompaction.summaryLine(forSummary: summary))
            item.timestamp = event.time
            item.turn = activeTurn
            item.step = activeStep
            item.sourceSummary = summary
            item.sourceKind = "compaction"
            items.append(item)
        case .sessionStatus(let status):
            if status.lowercased().hasPrefix("error:") {
                reportError("会话状态：\(status)")
            } else {
                statusLine = "Session: \(status)"
            }
        case .usage(let input, let output):
            inputTokens += input
            outputTokens += output
            if let index = items.indices.last(where: { items[$0].kind == .assistant && items[$0].turn == activeTurn }) {
                var usage = NativeTurnUsage()
                usage.uncachedInputTokens = input
                usage.outputTokens = output
                usage.totalTokens = input + output
                items[index].turnUsage = usage
            }
        case .exited(let reason):
            appendStatus("Agent exited: \(NativeLogRedaction.value(reason))")
            turnRunning = false
            resourceMeter.endTurn()
            syncIdleTimer()
        }
        capTranscriptItems()
    }

    /// Drops the oldest rows once the live transcript exceeds the cap. A
    /// streaming recent block or an explicitly paged older block is never the
    /// target: only the front is removed.
    private func capTranscriptItems() {
        let overflow = items.count - Self.maximumTranscriptItems
        guard overflow > 0 else { return }
        items.removeFirst(overflow)
        transcriptHasMore = true
    }

    private func finishStreamingAssistant() {
        flushStreamingText()
        if let index = items.indices.last, items[index].kind == .assistant, items[index].streaming {
            items[index].streaming = false
            items[index].bumpRenderRevision()
        }
    }

    private func finishStreamingReasoning() {
        flushStreamingText()
        for index in items.indices where items[index].kind == .reasoning && items[index].streaming {
            items[index].streaming = false
            items[index].bumpRenderRevision()
        }
    }

    /// The array form of `finishStreamingAssistant` + `finishStreamingReasoning`
    /// plus the stopped-tool sweep. Used when a restored history snapshot lands
    /// and must be prepared before it is painted or parked.
    private static func settleRestoredRows(_ rows: inout [ChatItem]) {
        if let index = rows.indices.last, rows[index].kind == .assistant, rows[index].streaming {
            rows[index].streaming = false
            rows[index].bumpRenderRevision()
        }
        for index in rows.indices where rows[index].kind == .reasoning && rows[index].streaming {
            rows[index].streaming = false
            rows[index].bumpRenderRevision()
        }
        for index in rows.indices where rows[index].toolState == .running {
            rows[index].toolState = .stopped
            rows[index].bumpRenderRevision()
        }
    }

    /// Applies every pending streamed delta to `items` now.
    ///
    /// Called at ordering boundaries (tool call/result, turn start/end, a
    /// history reload), when the person scrolls back to the bottom and by the
    /// throttled flush task. Taking the chunks is atomic on the main actor, so
    /// two flush paths can never apply the same text twice or out of order.
    func flushStreamingText() {
        streamFlushTask?.cancel()
        streamFlushTask = nil
        let chunks = streamAccumulator.take()
        guard !chunks.isEmpty else { return }
        MainThreadHangMonitor.mark("flushStreamingText.start")
        // Keep the draft's copy in step with the rows without scanning the
        // transcript. `begin` registered these ids when the rows appeared.
        for chunk in chunks {
            streamDraftTracker.append(chunk.text, to: chunk.itemID)
        }
        // Mutate the stored array in place: a `var next = items` copy makes the
        // buffer non-unique, so the first append copies the whole transcript.
        applyingStreamChunks = chunks.allSatisfy { $0.itemID == items.last?.id }
        items.applyStreamChunks(chunks)
        applyingStreamChunks = false
        MainThreadHangMonitor.mark("flushStreamingText.end")
        flushStreamDraft(immediately: false)
    }

    /// Hands the current streaming-row text to the off-main draft writer.
    /// `immediately` bypasses the 1 s throttle and is used when the App leaves
    /// the foreground, a turn ends or a durable message settles the row.
    private func flushStreamDraft(immediately: Bool) {
        // Never submit an empty tracker here: it would delete a draft that a
        // previous load deliberately kept for a still-running turn. Only
        // `clearStreamDraft()` may remove the file.
        guard !streamDraftTracker.items.isEmpty, let sessionID else { return }
        NativeStreamDraftStore.shared.submit(rows: streamDraftTracker.items,
                                             backend: backendID,
                                             sessionID: sessionID,
                                             flushNow: immediately)
    }

    /// Drops the painted display-only rows for a turn whose durable text has
    /// arrived or whose end was normal. The draft file is handled separately by
    /// `clearStreamDraft()`.
    private func removeInterruptedDraftRows(turn: Int?) {
        guard let turn else { return }
        items.removeAll { $0.isInterruptedDraft && $0.turn == turn }
    }

    /// Delete-or-rewrite after a durable settlement. Submitting the remaining
    /// rows (usually none) is what removes the file.
    private func clearStreamDraft() {
        guard let sessionID else { return }
        NativeStreamDraftStore.shared.submit(rows: streamDraftTracker.items,
                                             backend: backendID,
                                             sessionID: sessionID,
                                             flushNow: true)
    }

    private func scheduleStreamingFlush() {
        guard streamFlushTask == nil else { return }
        // Remote execution still renders on this phone. Thermal/low-power
        // pressure must cap the display even when no local host meter runs.
        let constrained = ProcessInfo.processInfo.isLowPowerModeEnabled
            || ProcessInfo.processInfo.thermalState != .nominal
        let level = max(resourceMeter.level, constrained ? .yellow : .green)
        let delay = level.streamUpdateIntervalNanoseconds
        streamFlushTask = Task { @MainActor [weak self] in
            try? await Task.sleep(nanoseconds: delay)
            guard !Task.isCancelled, let self else { return }
            self.streamFlushTask = nil
            self.flushStreamingText()
        }
    }

    private func eventItemID(_ event: HarnessEvent) -> String {
        guard let sessionID, let seq = event.seq else { return UUID().uuidString }
        let position = DSHEventMapper.position(of: seq)
        return "\(sessionID):\(position.dshSeq):part-\(position.part)"
    }

    private func appendIncoming(text: String, source: String, event: HarnessEvent,
                                idSuffix: String? = nil) {
        let base = eventItemID(event)
        var item = ChatItem(id: idSuffix.map { "\(base):\($0)" } ?? base,
                            kind: .context, title: Self.incomingTitle(for: source), text: text)
        item.timestamp = event.time
        item.turn = activeTurn
        item.step = activeStep
        item.sourceKind = source
        items.append(item)
    }

    static func incomingTitle(for source: String) -> String {
        switch source {
        case "subagent-settled": return "子任务状态更新"
        case "goal": return "继续执行目标"
        case "schedule": return "自动化任务"
        case "tool-jobs": return "后台任务状态更新"
        case "agent-message": return "收到任务消息"
        case "team-message": return "收到团队消息"
        case "webhook": return "收到外部事件"
        case "cordis-host-runner": return "插件状态更新"
        case "user-question-reply": return "回答先前等待中的问题"
        default: return "收到执行请求"
        }
    }

    /// A `Host` status row is a diagnostic, never transcript content the page
    /// draws (`visibleItems` drops `.status`). While the App is hidden it only
    /// invalidates the page for background CPU, so it waits for `.active` and
    /// the status log keeps the line either way.
    private func appendStatus(_ text: String) {
        transcriptGate.isForeground = isAppForeground
        if let row = transcriptGate.statusRow(text) { items.append(row) }
        Self.persistStatus(text)
    }

    private var lastLoggedGoal: String?

    /// Reads the goal projection; failures keep the last known goal.
    func refreshGoal() async {
        guard let harness, let sessionID else { return }
        do {
            let next = try await harness.goal(sessionID: sessionID)
            goal = next
            // The objective is user text: correlate on phase + length only.
            let summary = next.map { "\($0.phase.rawValue) len=\($0.objective.count)" } ?? "none"
            if summary != lastLoggedGoal {
                lastLoggedGoal = summary
                appendStatus("goal: \(summary)")
            }
        } catch {
            appendStatus("goal read failed: \(NativeLogRedaction.error(error))")
        }
    }

    private func scheduleNativeMetricsRefresh() {
        nativeMetricsRefreshTask?.cancel()
        nativeMetricsRefreshTask = Task { [weak self] in
            try? await Task.sleep(for: .milliseconds(120))
            guard !Task.isCancelled, let self else { return }
            await self.refreshNativeMetrics()
        }
    }

    /// One projection read for the optimistic session hand-off. Failure is not
    /// fatal: the normal background refresh retries once the page is up.
    private func loadProjectionValues(sessionID: String,
                                      transport: any DSHRemoteTransport) async -> JSONValue? {
        do {
            let response = try await transport.call("session/projections", args: .object([
                "request": .object(["sessionId": .string(sessionID)]),
            ]))
            return response["values"]
        } catch {
            return nil
        }
    }

    private func loadSessionGoal(sessionID: String,
                                 harness: any AgentHarness) async -> HarnessGoal? {
        try? await harness.goal(sessionID: sessionID)
    }

    /// Applies one projection snapshot to every layout-bearing composer value
    /// at once. Called both by the optimistic hand-off and by the background
    /// refresh, so they cannot disagree about the order of updates.
    private func applyProjectionValues(_ values: JSONValue?) {
        applyProjectionSnapshot(Self.projectionSnapshot(values))
    }

    private func applyProjectionSnapshot(_ snapshot: SessionProjectionSnapshot) {
        projectionValues = snapshot.values
        sessionStats = snapshot.stats
        tokenUsage = snapshot.usage
        contextPressure = snapshot.pressure
        contextBreakdown = snapshot.breakdown
    }

    /// Computes the whole snapshot in one nonisolated pass. The session switch
    /// runs it off the main actor; the background refresh uses the same code
    /// path, so both write exactly the same fields.
    private nonisolated static func projectionSnapshot(_ values: JSONValue?) -> SessionProjectionSnapshot {
        SessionProjectionSnapshot(
            values: values,
            stats: NativeSessionStats(value: values?["sessionStats"]),
            usage: NativeTokenUsage(value: values?["tokenUsage"]),
            pressure: NativeContextPressure(value: values?["contextPressure"]),
            breakdown: NativeContextBreakdown(value: values?["contextBreakdown"]))
    }

    func refreshNativeMetrics() async {
        guard let sessionID else { return }
        do {
            let transport = try await transportForManagement()
            let response = try await transport.call("session/projections", args: .object([
                "request": .object(["sessionId": .string(sessionID)]),
            ]))
            guard self.sessionID == sessionID else { return }
            applyProjectionValues(response["values"])
        } catch {
            appendStatus("Native conversation metrics unavailable: \(NativeLogRedaction.localizedError(error))")
        }
    }

    @discardableResult
    func rateMessage(_ messageID: String, positive: Bool) async -> Bool {
        guard let sessionID else { return false }
        do {
            let transport = try await transportForManagement()
            // The pin returns the business result inside the RPC value; a
            // rejected write is `{ok:false,error}` rather than a thrown error.
            try await MessageFeedbackClient(transport: transport)
                .rate(messageID: messageID, sessionID: sessionID, positive: positive)
            return true
        } catch {
            reportError("反馈没有提交成功，请重试。")
            return false
        }
    }

    // MARK: - Planned-restart policy

    /// One sample per minute; the RestartPolicy decides whether the sample is
    /// a reason to restart, and the restart only runs when no turn is in
    /// flight (the tool-call boundary).
    private func startRestartPolicyMonitor() {
        restartPolicyTask?.cancel()
        restartPolicyTask = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(for: .seconds(60))
                guard !Task.isCancelled, let self else { return }
                await self.evaluateRestartPolicy()
            }
        }
    }

    private func evaluateRestartPolicy() async {
        guard let host, let budget = restartPolicyBudget,
              let startedAt, isStarted, !parked, !hostLifecycleTransition else { return }
        let heap = await host.currentEngineHeapBytes()
        let atToolBoundary = currentBusyTurnSnapshot().allowsMaintenanceRestart && !busy
        let evaluation = RestartPolicy.standard.evaluate(
            engineHeapBytes: heap,
            heapBudgetBytes: budget.engineHeapBytes,
            uptime: Date().timeIntervalSince(startedAt),
            highSamples: restartPolicyHighSamples,
            webContentTerminated: restartPolicySawTermination,
            atToolBoundary: atToolBoundary)
        restartPolicyHighSamples = evaluation.nextHighSamples
        guard let trigger = evaluation.trigger else { return }
        restartPolicyHighSamples = 0
        restartPolicySawTermination = false
        appendStatus("Planned restart (\(trigger.rawValue)) at the tool-call boundary")
        do {
            try await host.plannedRestart(reason: "restart policy: \(trigger.rawValue)")
        } catch {
            appendStatus("Planned restart failed: \(NativeLogRedaction.localizedError(error))")
        }
    }

    // MARK: - Launch transcript snapshot

    private func snapshotURL(for sessionID: String) -> URL? {
        WorkspaceStorage.transcriptSnapshotURL(for: backendID, sessionID: sessionID)
    }

    /// Renders the last session's settled items before the host is ready.
    ///
    /// Reading and JSON-decoding a full cached transcript is disk work that
    /// used to run on the main actor at launch, exactly where the scene-update
    /// watchdog is already counting. The decode runs detached; only the row
    /// adoption (bounded by the page's render window) lands on the main actor.
    private func restoreCachedTranscriptIfAvailable() {
        guard items.isEmpty,
              let sessionID = WorkspaceStorage.currentSessionID(for: backendID) else { return }
        let urls = cachedTranscriptURLs(sessionID: sessionID)
        guard !urls.isEmpty else { return }
        cachedRestoreGeneration &+= 1
        let generation = cachedRestoreGeneration
        let backend = backendID
        Task { [weak self] in
            // Detached: the read/decode must not inherit the main actor.
            let cached = await Task.detached(priority: .userInitiated) {
                Self.decodeCachedTranscript(at: urls, backend: backend, sessionID: sessionID)
            }.value
            self?.applyCachedTranscript(cached, sessionID: sessionID, generation: generation)
        }
    }

    /// Applies one decoded cache read. A newer restore (or a session switch)
    /// supersedes it; an adoption that already painted leaves no empty window.
    private func applyCachedTranscript(_ cached: CachedTranscriptSnapshot?,
                                       sessionID: String, generation: Int) {
        guard generation == cachedRestoreGeneration,
              items.isEmpty,
              WorkspaceStorage.currentSessionID(for: backendID) == sessionID else { return }
        guard let cached else {
            // No readable snapshot: do not let an earlier read's seq describe
            // a cache that no longer exists.
            cachedSnapshotLastSeq.removeValue(forKey: sessionID)
            return
        }
        if let lastSeq = cached.lastSeq {
            cachedSnapshotLastSeq[sessionID] = lastSeq
        } else {
            cachedSnapshotLastSeq.removeValue(forKey: sessionID)
        }
        flushStreamingText()
        items = Self.chatItems(from: cached.items)
        guard !items.isEmpty else { return }
        isShowingCachedTranscript = true
        statusLine = "显示上次对话，引擎在后台启动…"
    }

    /// One session's cached tail, newest scope first (P18).
    private func cachedTranscriptURLs(sessionID: String) -> [URL] {
        [snapshotURL(for: sessionID),
         WorkspaceStorage.legacyTranscriptSnapshotURL(for: backendID, sessionID: sessionID)]
            .compactMap { $0 }
    }

    /// Reads one session's cached tail on the main actor. The envelope carries
    /// the scope, so a file that belongs to another backend or session is
    /// ignored rather than painted (P18). The phone's pre-envelope bare array
    /// still decodes.
    private func readCachedTranscript(sessionID: String) -> CachedTranscriptSnapshot? {
        let cached = Self.decodeCachedTranscript(at: cachedTranscriptURLs(sessionID: sessionID),
                                                 backend: backendID, sessionID: sessionID)
        if let lastSeq = cached?.lastSeq {
            cachedSnapshotLastSeq[sessionID] = lastSeq
        } else {
            cachedSnapshotLastSeq.removeValue(forKey: sessionID)
        }
        return cached
    }

    /// Pure decode with no actor state, safe to run off the main actor.
    private nonisolated static func decodeCachedTranscript(
        at urls: [URL], backend: BackendID, sessionID: String
    ) -> CachedTranscriptSnapshot? {
        for url in urls {
            guard let data = try? Data(contentsOf: url) else { continue }
            if let snapshot = CachedTranscriptCodec.decode(data, backend: backend,
                                                           sessionID: sessionID) {
                return snapshot
            }
        }
        return nil
    }

    /// Paints the cached tail of `id` and remembers what it replaced. Callers
    /// must finish with `endCachedPreview()` (the live read landed) or
    /// `discardCachedPreview()` (it did not).
    @discardableResult
    private func beginCachedPreview(for id: String, statusLine line: String) -> Bool {
        guard let cached = readCachedTranscript(sessionID: id) else { return false }
        let cachedItems = Self.chatItems(from: cached.items)
        guard !cachedItems.isEmpty else { return false }
        cachedPreview.begin(sessionID: id, current: .init(
            rows: items,
            statusLine: statusLine,
            transcriptReady: transcriptReady,
            showingCachedTranscript: isShowingCachedTranscript))
        flushStreamingText()
        items = cachedItems
        transcriptReady = true
        isShowingCachedTranscript = true
        statusLine = line
        return true
    }

    /// Paints a session this phone cached. Used when the drawer taps a session
    /// while the PC is unreachable: the content is readable, sending stays
    /// refused by `cachedPreview`, and the next online start opens it for real.
    @discardableResult
    func showCachedPreview(for id: String,
                           statusLine line: String = "离线 · 显示上次同步的对话") -> Bool {
        beginCachedPreview(for: id, statusLine: line)
    }

    /// The live read for the previewed session landed: the caller has already
    /// replaced `items`, so only the guard state is dropped.
    private func endCachedPreview() {
        guard cachedPreview.isPreviewing else { return }
        cachedPreview.end()
    }

    /// The switch did not land: put the previous transcript back. Sending is
    /// already refused while previewing, so this is about not lying on screen.
    private func discardCachedPreview() {
        guard let restore = cachedPreview.discard() else { return }
        flushStreamingText()
        items = restore.rows
        statusLine = restore.statusLine
        transcriptReady = restore.transcriptReady
        isShowingCachedTranscript = restore.showingCachedTranscript
    }

    private static func chatItems(from cached: [CachedTranscriptItem]) -> [ChatItem] {
        cached.compactMap { item in
            guard let kind = CachedTranscriptItemKind.chatKind(from: item.kind) else { return nil }
            return ChatItem(id: item.id, kind: kind, title: item.title, text: item.text)
        }
    }

    /// Saves the settled items so the next launch can paint immediately.
    ///
    /// Main-actor cost is a CoW array capture plus the URL check. Filtering,
    /// mapping, JSON encoding and the atomic write happen on the snapshot
    /// writer's serial queue; the writer coalesces to the latest submit.
    private func persistTranscriptSnapshot() {
        guard !isShowingCachedTranscript, let sessionID else { return }
        MainThreadHangMonitor.mark("persistTranscriptSnapshot.start")
        // The writer resolves the URL and its directory on its own queue, so
        // the main actor only retains the CoW items buffer.
        TranscriptSnapshotWriter.shared.submit(items: items,
                                               backend: backendID,
                                               sessionID: sessionID,
                                               lastSeq: lastSeq)
        // Remember the seq of the snapshot this process just published so a
        // later evidence line can report it without re-reading the file.
        if let lastSeq {
            cachedSnapshotLastSeq[sessionID] = lastSeq
        } else {
            cachedSnapshotLastSeq.removeValue(forKey: sessionID)
        }
        MainThreadHangMonitor.mark("persistTranscriptSnapshot.end")
    }

    /// One short line of a raw host message (the full text stays in
    /// `chat-status.log`). Keeps the friendly UI readable without hiding the
    /// engineering cause.
    static func condensed(_ message: String) -> String {
        let line = message.split(whereSeparator: { $0.isNewline }).first.map(String.init) ?? message
        let trimmed = line.trimmingCharacters(in: .whitespaces)
        return trimmed.count > 120 ? String(trimmed.prefix(120)) + "…" : trimmed
    }

    /// 宿主回来的失败原话常常是英文并带接口域名,认得出的翻成一句中文;
    /// 认不出的在中文后面带上一行精简原话,否则用户截图里看不到真实原因
    /// (线上反馈:引擎中断和 400 都被说成「模型服务出错了」)。
    /// 完整原话照旧写进 chat-status.log 供诊断导出。
    static func userFacingFailure(_ raw: String) -> String {
        let lower = raw.lowercased()
        Self.appendDiagnostic(NativeLogRedaction.failedTurn(raw))
        // Condensed is not enough on screen: mask URLs and credentials, keep the words.
        let detail = ScreenSafeText.condensed(raw)
        // 引擎自己的生命周期失败(后台暂停收尾失败、宿主进入 Failed)不是模型服务的问题。
        if lower.contains("host state does not allow") || lower.contains("dsh host failed")
            || lower.contains("did not quiesce") || lower.contains("drain window")
            || lower.contains("host is not started") {
            return "引擎中断了，请恢复引擎后重试（\(detail)）"
        }
        // 400:请求本身被拒,常见于会话里留着没有结果的工具调用。
        if lower.contains("invalid_request") || lower.contains("bad request")
            || lower.contains(" 400") || lower.hasPrefix("400") {
            return "模型服务拒绝了这次请求（400：\(detail)）"
        }
        if lower.contains("403") || lower.contains("forbidden") || lower.contains("host_not_allowed")
            || lower.contains("not on the configured allow-list") {
            return "模型服务拒绝访问（403，检查服务地址与允许列表）"
        }
        if lower.contains("404") || lower.contains("not found") || lower.contains("no such model") {
            return "模型或地址不对（404，检查模型名与接口地址）"
        }
        if lower.contains("429") || lower.contains("too many") || lower.contains("rate limit") {
            return "请求太频繁（429）"
        }
        if lower.contains("key") || lower.contains("auth") || lower.contains("401") || lower.contains("unauthor") {
            return "密钥不被接受（401）"
        }
        if lower.contains("quota") || lower.contains("insufficient") || lower.contains("balance") || lower.contains("402") {
            return "额度用完"
        }
        if lower.contains("timeout") || lower.contains("timed out") || lower.contains("deadline") {
            return "等太久"
        }
        if lower.contains("network") || lower.contains("offline") || lower.contains("connect") {
            return "连不上模型服务"
        }
        if lower.contains("not running") || lower.contains("not started") || lower.contains("no host") || lower.contains("missing") {
            return "引擎停了"
        }
        if lower.contains("error") || lower.contains("failed") || lower.contains("500") {
            return "模型服务出错了（\(detail)）"
        }
        return "没发出去（\(detail)）"
    }

    static func appendDiagnostic(_ line: String) {
        statusLog.appendRaw(line)
    }

    /// 上一轮失败后可以原样重发的那一条;清掉草稿就不还字(Ato 定的)。
    var failedPrompt: (String, [HarnessAttachment])?
    /// 失败行挂在产生它的那一条下面,不是永远挂在最后一条。
    var failedItemID: String?

    /// One local queue line per optimistically appended user message: the
    /// states official `QueueDock` distinguishes before a durable inbox row
    /// carries the submission (`queue/sending` plus its live/mutable row).
    enum NativeQueueLine: String, Equatable {
        case queued = "已排队"
        case sending = "发送中…"
        case steered = "已并入当前任务"
    }

    /// Local queue lines keyed by `ChatItem.id`, in submission order. The Host
    /// admits one queued input per turn, so only the oldest queued line becomes
    /// `sending` when its turn starts (see `promoteQueuedToSending`).
    private(set) var queueLines: [String: NativeQueueLine] = [:]
    private(set) var queueLineOrder: [String] = []
    /// Prompt RPC identity of each local queue line. Official `QueueDock`
    /// dedupes a local submission echo against the durable inbox row by this
    /// id; carrying it here lets the phone do the same when the projection
    /// exposes `source.rpcId`.
    private(set) var queueLineRequests: [String: String] = [:]
    /// Prompt RPC identity of the most recent successful `send`. The composer
    /// uses it to tie the local row to the durable queue/inbox row the same way
    /// official `QueueDock` ties `pendingSubmissions` by rpcId.
    private(set) var lastPromptRequestID: String?

    /// Read-only string view kept for previews and status logging.
    var queueLabel: [String: String] { queueLines.mapValues(\.rawValue) }

    func markQueued(itemID: String, requestID: String? = nil) {
        queueLines[itemID] = .queued
        if !queueLineOrder.contains(itemID) { queueLineOrder.append(itemID) }
        if let requestID, !requestID.isEmpty { queueLineRequests[itemID] = requestID }
    }

    func markSteered(itemID: String) {
        queueLines[itemID] = .steered
        if !queueLineOrder.contains(itemID) { queueLineOrder.append(itemID) }
    }

    /// Drop every local queue line (session switch, turn end, cancel).
    func clearQueueLines() {
        guard !queueLines.isEmpty else { return }
        queueLines.removeAll()
        queueLineOrder.removeAll()
        queueLineRequests.removeAll()
    }

    private func clearQueueLine(itemID: String) {
        queueLines[itemID] = nil
        queueLineOrder.removeAll { $0 == itemID }
        queueLineRequests[itemID] = nil
    }

    /// 回复一旦开始流式输出,这条消息就已经送达:「发送中…」必须收掉,
    /// 否则它会一直挂在用户消息下面(线上反馈)。
    private func clearSendingLabels() {
        // Even removeAll on an unchanged @Observable array invalidates its
        // readers. Keep the composer quiet while text is only being buffered.
        guard queueLineOrder.contains(where: {
            queueLines[$0] == .sending || queueLines[$0] == nil
        }) else { return }
        for id in queueLineOrder where queueLines[id] == .sending {
            queueLines[id] = nil
            queueLineRequests[id] = nil
        }
        queueLineOrder.removeAll { queueLines[$0] == nil }
    }

    /// 宿主真正开始处理这一条时,把「已排队」换成「发送中…」。
    ///
    /// A turn admits exactly one queued input, so promoting every label turned
    /// three queued messages into three simultaneous 「发送中…」 rows (the
    /// duplicate-pending-row report). Only the oldest queued line advances.
    private func promoteQueuedToSending() {
        guard let next = queueLineOrder.first(where: { queueLines[$0] == .queued }) else { return }
        queueLines[next] = .sending
    }

    #if DEBUG
    func debugInstallNativeMetricsPreview() {
        sessionStats = NativeSessionStats(value: .object([
            "turns": .number(5), "steps": .number(17), "llmMs": .number(42_000),
            "toolMs": .number(8_000), "ttftMs": .number(6_000), "ttftSteps": .number(5),
            "decodeMs": .number(40_000), "decodeTokens": .number(2_160),
        ]))
        tokenUsage = NativeTokenUsage(uncachedInputTokens: 50_000, outputTokens: 8_000,
                                      cacheReadTokens: 750_000, cacheWriteTokens: 200_000)
        contextPressure = NativeContextPressure(value: .object([
            "projectedTokens": .number(100_000), "contextWindow": .number(1_000_000),
        ]))
        contextBreakdown = NativeContextBreakdown(value: .object([
            "systemTokens": .number(20_000), "toolsTokens": .number(30_000), "messageTokens": .number(50_000),
        ]))
    }

    /// 确定性状态:一条失败消息加下面那行「没发出去 · 重试」。
    func debugInjectFailure(text: String = "整理一下这周的日志") {
        let id = "debug-failure-\(UUID().uuidString.prefix(4))"
        items.append(ChatItem(id: id, kind: .user, title: "You", text: text))
        failedItemID = id
        failedPrompt = (text, [])
        userFacingError = "没发出去"
    }

    /// 确定性状态:一条带工具行、代码块和两段正文的助手回复。
    func debugInjectAssistant() {
        items.append(ChatItem(id: "debug-assistant-tool", kind: .toolCall, title: "工具",
                              text: "Read · Package.swift"))
        let body = """
        先看了工程的入口,`.build` 目录已经在忽略列表里。

        ```swift
        let scheme = "PhoneDSHProbe"
        let destination = "platform=iOS Simulator"
        ```

        接下来我会把这一段改动落到 `ChatPage.swift`,然后重新编译验证。
        """
        items.append(ChatItem(id: "debug-assistant-body", kind: .assistant, title: "DSH", text: body))
    }

    /// 确定性状态:一段多轮工具调用(含一条失败),用来验收收纳后的行高。
    func debugInjectToolRun() {
        let calls: [(String, String, Bool?)] = [
            ("bash", "ls -la /dsh/workspace", nil),
            ("", "total 12 drwxr-xr-x 3 user staff 96 demo", false),
            ("bash", "rg --json TODO Sources/", nil),
            ("", "{\"path\":\"Sources/PhoneDSH/PhoneDSH.swift\",\"line\":12}", false),
            ("open_page", "https://example.com/news", nil),
            ("", "403 forbidden: upstream refused the request", true),
            ("bash", "cat /dsh/workspace/demo/native-ui.md", nil),
            ("", "# 标题\n正文第一段", false),
        ]
        for (index, entry) in calls.enumerated() {
            let id = "debug-tools-\(index)"
            if entry.2 == nil {
                items.append(ChatItem(id: id, kind: .toolCall, title: "Tool call: \(entry.0)", text: entry.1))
            } else {
                items.append(ChatItem(id: id, kind: .toolResult(isError: entry.2 == true),
                                      title: entry.2 == true ? "Tool error" : "Tool result", text: entry.1))
            }
        }
    }

    /// 确定性状态:一条排队中的消息。
    func debugInjectQueued(text: String = "把这周的日志按天归档") {
        let id = "debug-queued-\(UUID().uuidString.prefix(4))"
        items.append(ChatItem(id: id, kind: .user, title: "You", text: text))
        markQueued(itemID: id)
    }
    #endif

    /// 重试失败的这一轮:同一条内容重新入队。
    func retryFailedPrompt() async -> Bool {
        guard let (text, attachments) = failedPrompt else { return false }
        let pendingID = failedItemID
        // 重试期间那条下面只留一个状态:先把失败行摘掉、挂上「发送中…」,
        // 失败回来再把它挂回去——两行同时出现,人会以为消息发出去又没发。
        if let pendingID {
            failedItemID = nil
            queueLines[pendingID] = .sending
            if !queueLineOrder.contains(pendingID) { queueLineOrder.append(pendingID) }
        }
        clearError()
        let ok = await send(text, attachments: attachments, reusing: pendingID)
        if let pendingID { clearQueueLine(itemID: pendingID) }
        failedItemID = ok ? nil : pendingID
        if ok { failedPrompt = nil } else { failedPrompt = (text, attachments) }
        return ok
    }

    private func reportError(_ text: String) {
        guard silentLaunchDepth == 0 else {
            // PLAN §2.1 phase B: an orchestrator-owned boot never raises a
            // user-facing engine error. The persisted status log keeps the
            // fact; the page shows nothing until the user asks for the engine.
            Self.persistStatus("silent launch error: \(NativeLogRedaction.value(text))")
            return
        }
        userFacingError = text
        statusLine = text
        // The user keeps the actionable wording on screen; the persisted
        // diagnostic line records only the value's length and a hash prefix so
        // a host error that echoes a prompt or a credential cannot leak.
        items.append(ChatItem(kind: .status, title: "Host", text: text))
        Self.persistStatus("error: \(NativeLogRedaction.value(text))")
    }

    /// Status rows also go to `Documents/chat-status.log` so a host error can
    /// be read back from the device container after the fact (the transcript
    /// itself lives only in memory).
    static let statusLogURL: URL = ChatStatusLogWriter.defaultURL

    /// Bounded, off-main, size-rotated writer (W1-E). The URL stays public for
    /// diagnostics exports; every line goes through the serial writer.
    private static let statusLog = ChatStatusLogWriter.shared

    private static func persistStatus(_ text: String) {
        statusLog.append(text)
    }

    private static func render(_ arguments: JSONValue) -> String {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.prettyPrinted, .sortedKeys, .withoutEscapingSlashes]
        if let data = try? encoder.encode(arguments), let text = String(data: data, encoding: .utf8) {
            return text
        }
        return "\(arguments)"
    }

    /// Keep DSH's idempotency key across an ambiguous transport failure so a
    /// user retry cannot append the same prompt a second time. Only the digest
    /// and opaque request ID are persisted; prompt and attachment contents are
    /// never written to defaults by this retry path.
    private static func retryableRequest(operation: String, text: String,
                                         attachments: [HarnessAttachment],
                                         scope: String, sessionID: String) -> (String, String) {
        var material = Data()
        func append(_ bytes: Data) {
            var length = UInt64(bytes.count).bigEndian
            withUnsafeBytes(of: &length) { material.append(contentsOf: $0) }
            material.append(bytes)
        }
        // D2: the same text on the phone and the PC must not reuse a requestId.
        append(Data(scope.utf8))
        append(Data(sessionID.utf8))
        append(Data(operation.utf8))
        append(Data(text.utf8))
        for attachment in attachments {
            append(Data(attachment.name.utf8))
            append(Data(attachment.mimeType.utf8))
            append(attachment.data)
        }
        let fingerprint = SHA256.hash(data: material).map { String(format: "%02x", $0) }.joined()
        var stored = UserDefaults.standard.dictionary(forKey: retryableRequestIDsDefaultsKey) as? [String: String] ?? [:]
        let requestID: String
        if let existing = stored[fingerprint] {
            requestID = existing
        } else {
            requestID = UUID().uuidString
            stored[fingerprint] = requestID
            if stored.count > 64 {
                let stale = stored.keys.sorted().prefix(stored.count - 64)
                for key in stale { stored[key] = nil }
            }
            UserDefaults.standard.set(stored, forKey: retryableRequestIDsDefaultsKey)
        }
        return (fingerprint, requestID)
    }

    private static func completeRetryableRequest(fingerprint: String, requestID: String) {
        var stored = UserDefaults.standard.dictionary(forKey: retryableRequestIDsDefaultsKey) as? [String: String] ?? [:]
        guard stored[fingerprint] == requestID else { return }
        stored[fingerprint] = nil
        UserDefaults.standard.set(stored, forKey: retryableRequestIDsDefaultsKey)
    }

    private static func describe(_ reason: HarnessTurnEnd) -> String {
        switch reason {
        case .completed: return "completed"
        case .cancelled: return "cancelled"
        case .failed(let message): return "failed — \(message)"
        case .budgetExhausted(let message): return "budget exhausted — \(message)"
        }
    }

    /// The wire `turn/end.reason.kind` used by the official turn-process row.
    /// Fallbacks only matter for backends that do not preserve the raw kind.
    private static func rawTurnEndKind(_ reason: HarnessTurnEnd) -> String {
        switch reason {
        case .completed: return "completed"
        case .cancelled: return "aborted"
        case .failed: return "error"
        case .budgetExhausted: return "max-tokens"
        }
    }

    // MARK: Workspace files

    func refreshFiles(debounced: Bool = false) {
        // PC artifacts stay on the computer in v1; no local page origin or
        // workspace mirror exists for them. Never scan the phone workspace
        // under a PC model (P18: PC sessions are not local sessions).
        guard capabilities.localFilePreview else {
            files = []
            previewPath = nil
            previewText = nil
            return
        }
        if debounced {
            fileRefresh.requestDebounced(root: materializedWorkspace)
        } else {
            fileRefresh.requestImmediately(root: materializedWorkspace)
        }
    }

    /// Await a scan started at (or after) this call. Used where the caller
    /// reads `files`/`fileIndex` immediately afterwards.
    func refreshFilesAndWait() async {
        guard capabilities.localFilePreview else {
            files = []
            previewPath = nil
            previewText = nil
            return
        }
        await fileRefresh.requestImmediatelyAndWait(root: materializedWorkspace)
    }

    private func applyWorkspaceFileSnapshot(root: URL, files: [WorkspaceFile]) {
        // The controller already checks this; keep the state guard here too so
        // a stale result can never land after a workspace switch.
        guard root == materializedWorkspace else { return }
        if self.files != files { self.files = files }
        resourceMeter.updateWorkspace(files: files)
        if let previewPath, fileIndex.file(atPath: previewPath) == nil {
            self.previewPath = nil; previewText = nil
        }
    }

    func preview(_ file: WorkspaceFile) {
        guard capabilities.localFilePreview else {
            previewPath = file.relativePath
            previewText = nil
            return
        }
        let url = materializedWorkspace.appendingPathComponent(file.relativePath)
        previewPath = file.relativePath
        guard let data = try? Data(contentsOf: url) else { previewText = "(unreadable)"; return }
        let limit = 24 * 1024
        let slice = data.prefix(limit)
        if let text = String(data: slice, encoding: .utf8) {
            previewText = text + (data.count > limit ? "\n… (\(data.count) bytes, truncated)" : "")
        } else {
            previewText = "(binary, \(data.count) bytes)"
        }
    }

    func clearTranscript() {
        flushStreamingText()
        // The local tail is being erased; a draft that would paint part of it
        // back on reload must go too.
        streamDraftTracker.clearAll()
        if let sessionID { NativeStreamDraftStore.shared.delete(backend: backendID, sessionID: sessionID) }
        items.removeAll()
        inputTokens = 0; outputTokens = 0; modelRequests = 0
    }
}

#if DEBUG
extension ChatModel {
    /// Drives the production reducer without a host, relay or model request.
    func debugHandleHarnessEvent(_ event: HarnessEvent) {
        handle(event)
    }

    /// Drives the real read-back reconciliation against this model's injected
    /// outbox instead of a startup scan or a live engine.
    func debugReconcileOutboxEntry(_ entry: SendOutboxEntry) async {
        await reconcileOutboxEntry(entry)
    }

    /// Preview-only: park a message state that normally comes from a live turn
    /// so the failure and queued screens can be reviewed without a model.
    func debugInstallPreviewState(failedItemID itemID: String?, error: String?, queue: [String: String]) {
        failedItemID = itemID
        userFacingError = error
        clearQueueLines()
        for (id, label) in queue {
            let line = NativeQueueLine(rawValue: label) ?? .queued
            queueLines[id] = line
            if !queueLineOrder.contains(id) { queueLineOrder.append(id) }
        }
    }

    /// Debug-only sample conversation, opened with `-uiPreview sample`. It never
    /// touches the network or the host: the items are fabricated here so a
    /// reviewer can see a full thread (markdown, a tool result, a failed message
    /// and a pending card) on a machine with no model configured. Release builds
    /// do not contain this code, and the launch argument is ignored there.
    static var sampleRequested: Bool {
        let arguments = ProcessInfo.processInfo.arguments
        guard let index = arguments.firstIndex(of: "-uiPreview"),
              arguments.count > index + 1 else { return false }
        return arguments[index + 1] == "sample"
    }

    static func installSampleConversationIfRequested() {
        guard sampleRequested else { return }
        let model = ChatModel.shared
        // Never cover a conversation that is actually running: the sample only
        // fills an idle, empty debug surface.
        guard !model.turnRunning, !model.busy, !model.keepingAlive else { return }
        model.items = [
            ChatItem(kind: .user, title: "", text: "把示例项目的测试跑一遍，失败的顺手修掉"),
            ChatItem(kind: .assistant, title: "", text: """
            先看一下它现在有什么测试。

            | 目标 | 用例 | 上次结果 |
            | --- | --- | --- |
            | ProbeKit | 42 | 通过 |
            | PhoneDSHProbe | 18 | 2 个失败 |

            失败的两个都在格式化这一层：
            ```swift
            func relative(_ date: Date) -> String {
                if seconds < 60 { return "刚刚" }
                return minuteText(seconds)
            }
            ```
            """),
            ChatItem(kind: .toolCall, title: "运行测试", text: "swift test --filter SessionTime"),
            ChatItem(kind: .toolResult(isError: false), title: "运行测试", text: "18 tests, 2 failures"),
            ChatItem(kind: .toolResult(isError: true), title: "运行测试", text: "第二个断言失败：期望「刚刚」，实际「0 分钟前」"),
            ChatItem(kind: .assistant, title: "", text: """
            第二个用例的边界写错了：不到一分钟的分支没有命中，落到了按分钟计算那一支。改法是把这个判断提前，并且给 59 秒和 60 秒各加一条用例。

            改完我会再跑一遍全量，把两个失败一起验证，然后把 diff 贴上来。
            """),
            ChatItem(kind: .toolCall, title: "读取文件", text: "Tests/SessionTimeTests.swift"),
            ChatItem(kind: .toolResult(isError: false), title: "读取文件", text: "42 行"),
            ChatItem(kind: .assistant, title: "", text: "已经改好了，正在跑最后一遍。", streaming: true)
        ]
        model.pendingPermission = ChatPermission(
            id: "sample-permission",
            tool: "run_command",
            summary: "运行 swift test --filter SessionTime")
        model.pendingQuestion = HarnessQuestion(
            requestID: "sample-question",
            prompt: "两个失败的用例怎么处理？",
            options: ["都修掉", "先跳过"])
    }
}
#endif
