// SPDX-License-Identifier: MIT

import CoreGraphics
import Foundation
import PhoneDSHAgentCore
import PhoneDSHBot

/// What the Bot is doing, in the vocabulary the status line and the fish
/// avatar share. `rawValue` is part of that seam: the fish unit maps these
/// names onto its own work style, so they must not be renamed.
enum BotActivityCategory: String, Equatable, Sendable, CaseIterable {
    case thinking
    case reading
    case searching
    case browsing
    case running
    case writing
    case memory
    case messaging
    case reviewing
    /// A pending human decision always wins over the current work phase.
    case waiting
    /// Reply text is arriving right now (not committed paragraphs).
    case replying
    case generic
}

/// One resolved tool status: the category always follows the tool name (the
/// fish avatar uses it), while `text` may be the model's own `description`.
struct BotToolActivityPhrase: Equatable, Sendable {
    var category: BotActivityCategory
    /// Empty means "no concrete text": the live line rotates the category's
    /// generic phrases and the drawer shows its primary phrase.
    var text: String
}

/// Pure tool → category/phrase table plus the timing state machine for the
/// single activity line. No SwiftUI, no clock: callers pass `now` in
/// milliseconds so the whole file is deterministic in unit tests.
enum BotActivityPhrases {
    typealias RuntimeJSON = PhoneDSHBot.BotJSONValue

    // MARK: - Tool table

    private struct Rule {
        var category: BotActivityCategory
        var phrase: String
        /// Argument keys tried in order for the `· target` suffix.
        var targetKeys: [String] = []
        /// Render an URL target as its host instead of its last path segment.
        var targetIsURL = false
        /// Use only the first element when the target is a string array.
        var targetArray = false
    }

    /// Every tool the Bot can actually call: the DSH native allowlist from
    /// `plugins/bot-runtime/src/prompt/assemble.ts`, the `mcp__phone__` catalog
    /// in `Sources/PhoneDSHBot/MCP/BotToolCatalog.swift`, the device discovery
    /// tools, and the native Android/Bluetooth tools forwarded through the
    /// same `mcp__phone__` namespace. Keys are the bare, lowercased tool name.
    ///
    /// `targetKeys` may only name human-readable values: a file name, search
    /// term, site domain, task title, Bot name, routine title or device display
    /// name. Internal IDs (job/agent/task/routine/device/request), Android
    /// package/permission values and approval action codes are deliberately
    /// absent, so a tool with no human value renders its phrase alone.
    private static let rules: [String: Rule] = [
        // DSH native tools (PHONE_NATIVE_TOOLS).
        "bash": Rule(category: .running, phrase: "正在处理"),
        "read": Rule(category: .reading, phrase: "在翻文件",
                     targetKeys: ["path", "file_path", "filePath"]),
        "write": Rule(category: .writing, phrase: "在写文件",
                      targetKeys: ["path", "file_path", "filePath"]),
        "edit": Rule(category: .writing, phrase: "在改文件",
                     targetKeys: ["path", "file_path", "filePath"]),
        "glob": Rule(category: .searching, phrase: "在找文件",
                     targetKeys: ["pattern", "path"]),
        "grep": Rule(category: .searching, phrase: "在搜内容",
                     targetKeys: ["pattern", "include", "path"]),
        "web_search": Rule(category: .searching, phrase: "在网上搜",
                           targetKeys: ["query", "queries"], targetArray: true),
        "web_fetch": Rule(category: .browsing, phrase: "在开网页",
                          targetKeys: ["url"], targetIsURL: true),
        "job_list": Rule(category: .running, phrase: "看看进展"),
        "job_output": Rule(category: .running, phrase: "等待结果"),
        "job_kill": Rule(category: .running, phrase: "停止任务"),
        "todo_write": Rule(category: .writing, phrase: "整理待办"),
        "create_goal": Rule(category: .writing, phrase: "定个目标",
                            targetKeys: ["objective"]),
        "get_goal": Rule(category: .reading, phrase: "看看目标"),
        "update_goal": Rule(category: .writing, phrase: "更新目标",
                            targetKeys: ["objective"]),

        // Bot card, team, memory and routine tools (mcp__phone__*).
        "sendtouser": Rule(category: .messaging, phrase: "整理回复"),
        "send_to_user": Rule(category: .messaging, phrase: "整理回复"),
        "ask_user": Rule(category: .messaging, phrase: "想问问你",
                         targetKeys: ["question"]),
        "show_next_steps": Rule(category: .messaging, phrase: "给你选项"),
        "show_attachment": Rule(category: .messaging, phrase: "送上附件",
                                targetKeys: ["path"]),
        "show_document": Rule(category: .reading, phrase: "打开文档",
                              targetKeys: ["title", "path"]),
        "show_progress": Rule(category: .writing, phrase: "更新进度",
                              targetKeys: ["title"]),
        "show_checklist": Rule(category: .writing, phrase: "列个清单",
                               targetKeys: ["title"]),
        "show_link": Rule(category: .messaging, phrase: "放上链接",
                          targetKeys: ["url", "links"], targetIsURL: true),
        "updatememory": Rule(category: .memory, phrase: "在记笔记",
                             targetKeys: ["path"]),
        "readmemory": Rule(category: .memory, phrase: "在翻记忆",
                           targetKeys: ["path"]),
        "recallmemory": Rule(category: .memory, phrase: "回想一下",
                             targetKeys: ["query"]),
        "task": Rule(category: .messaging, phrase: "启动子任务",
                     targetKeys: ["task_title", "description"]),
        "awaittask": Rule(category: .running, phrase: "等子任务结果"),
        "stopsubagent": Rule(category: .running, phrase: "停止子任务"),
        "updateroutine": Rule(category: .writing, phrase: "修改例行任务",
                              targetKeys: ["title"]),
        "listroutines": Rule(category: .reading, phrase: "看看例行任务"),
        "requestapproval": Rule(category: .messaging, phrase: "请你确认",
                                targetKeys: ["detail"]),
        "sendtoagent": Rule(category: .messaging, phrase: "给其他 Bot 发消息",
                            targetKeys: ["bot_name"]),
        "createteammate": Rule(category: .messaging, phrase: "创建协作 Bot",
                               targetKeys: ["name"]),
        "botvolatilecontext": Rule(category: .reading, phrase: "看看情况"),

        // Device discovery (BotDeviceToolProvider).
        "bluetooth.scan": Rule(category: .searching, phrase: "找找设备"),
        "network.browse": Rule(category: .searching, phrase: "看看网络"),

        // Native Android tools forwarded through mcp__phone__.
        "android_connect": Rule(category: .running, phrase: "连接手机"),
        "android_status": Rule(category: .reading, phrase: "看看手机状态"),
        "android_device_info": Rule(category: .reading, phrase: "看设备信息"),
        "android_shell": Rule(category: .running, phrase: "在手机上操作"),
        "android_screenshot": Rule(category: .reading, phrase: "看看屏幕"),
        "android_ui_dump": Rule(category: .reading, phrase: "看看界面"),
        "android_tap": Rule(category: .running, phrase: "点点屏幕"),
        "android_swipe": Rule(category: .running, phrase: "滑一下屏幕"),
        "android_key": Rule(category: .running, phrase: "按一下键"),
        "android_input_text": Rule(category: .running, phrase: "输入文字"),
        "android_launch_app": Rule(category: .running, phrase: "打开应用"),
        "android_force_stop": Rule(category: .running, phrase: "关掉应用"),
        "android_clear_app_data": Rule(category: .running, phrase: "清除应用数据"),
        "android_set_app_enabled": Rule(category: .running, phrase: "启用或停用应用"),
        "android_install_apk": Rule(category: .running, phrase: "安装应用",
                                    targetKeys: ["path"]),
        "android_install_existing_app": Rule(category: .running, phrase: "恢复应用"),
        "android_uninstall_app": Rule(category: .running, phrase: "卸载应用"),
        "android_app_permission": Rule(category: .running, phrase: "调整应用权限"),
        "android_list_packages": Rule(category: .searching, phrase: "看看有哪些应用",
                                      targetKeys: ["query"]),
        "android_package_info": Rule(category: .reading, phrase: "看看应用信息"),
        "android_list_users": Rule(category: .reading, phrase: "看看用户"),
        "android_open_uri": Rule(category: .browsing, phrase: "打开链接",
                                 targetKeys: ["uri", "url"], targetIsURL: true),
        "android_logcat": Rule(category: .reading, phrase: "看看手机情况"),
        "android_list_apk_files": Rule(category: .searching, phrase: "找找安装包"),
        "android_delete_apk_file": Rule(category: .running, phrase: "删除安装包",
                                        targetKeys: ["path"]),
        "android_command_help": Rule(category: .reading, phrase: "看看怎么操作"),

        // Native Bluetooth tools forwarded through mcp__phone__.
        "ble_devices": Rule(category: .searching, phrase: "找找设备"),
        "ble_read": Rule(category: .reading, phrase: "看看设备状态",
                         targetKeys: ["device_name", "deviceName"]),
        "ble_alert": Rule(category: .running, phrase: "让设备提醒",
                          targetKeys: ["device_name", "deviceName"]),
        "ble_link_tools": Rule(category: .reading, phrase: "看看设备功能",
                               targetKeys: ["device_name", "deviceName"]),
        "ble_link_call": Rule(category: .running, phrase: "操作设备",
                              targetKeys: ["device_name", "deviceName"]),
        "ble_link_result": Rule(category: .reading, phrase: "看看设备反馈",
                                targetKeys: ["device_name", "deviceName"]),
    ]

    private static let genericRule = Rule(category: .generic, phrase: "处理中")
    /// Chat tool rows have no "running…" tense of their own; unknown tools
    /// still get a readable row title instead of the raw wire name.
    private static let genericToolRowLabel = "工具操作"

    /// Resolve one `tool/call`. A model-written `description`/`summary`/`label`
    /// always wins over the category phrase; the category still follows the
    /// tool name so the fish avatar keeps its reading/searching/… style.
    static func toolActivity(forToolNamed rawName: String,
                             arguments: [String: RuntimeJSON]) -> BotToolActivityPhrase {
        let rule = rules[bareToolName(rawName).lowercased()] ?? genericRule
        if let described = cleanedModelText(modelText(arguments)) {
            return BotToolActivityPhrase(category: rule.category, text: described)
        }
        // Unknown tools (and known tools deliberately left generic) rotate the
        // generic phrases instead of leaking a raw tool name.
        guard rule.category != .generic else {
            return BotToolActivityPhrase(category: .generic, text: "")
        }
        let target = targetText(rule: rule, arguments: arguments)
        return BotToolActivityPhrase(category: rule.category,
                                     text: target.isEmpty ? rule.phrase : "\(rule.phrase) · \(target)")
    }

    /// Human action name for one Bot chat tool row. UI-card tools reuse the
    /// host's zh effect labels (「询问用户」「显示进度卡片」…); every other
    /// tool reuses the activity phrase table. Unknown tools fall back to a
    /// generic label, never the raw wire name.
    static func toolRowLabel(forToolNamed rawName: String) -> String {
        let effect = BotToolEffectClassifier.effect(for: rawName)
        if effect.known, effect.ui, !effect.label.isEmpty { return effect.label }
        let rule = rules[bareToolName(rawName).lowercased()] ?? genericRule
        return rule.category == .generic ? genericToolRowLabel : rule.phrase
    }

    /// The collapsed Bot tool row's one-line summary for a failed call. The
    /// recorded output can be a wire error with internal terms; keep the user
    /// action instead. `NativeDisclosureRow` applies the single-line limit.
    static func toolRowSummary(forErrorText raw: String) -> String {
        let lower = raw.lowercased()
        if lower.contains("unauthorized") || lower.contains("identity-bridge")
            || lower.contains("did not accept the call registration")
            || raw.contains("与 App 的连接已失效") {
            // The Worker's final identity-reclaim error and this row share one
            // short sentence; see IDENTITY_RECLAIM_FAILED_REASON.
            return "与 App 的连接已失效，已尝试恢复，请稍后重试。"
        }
        if lower.contains("timed out") || lower.contains("timeout") || raw.contains("超时") {
            return "操作超时，请稍后再试"
        }
        if lower.contains("not allowed") || lower.contains("denied") || lower.contains("rejected")
            || raw.contains("未允许") || raw.contains("拒绝") {
            return "操作未被允许"
        }
        return "操作没有完成，请稍后再试"
    }

    /// The category alone, for callers that only need the avatar style.
    static func category(forToolNamed rawName: String) -> BotActivityCategory {
        (rules[bareToolName(rawName).lowercased()] ?? genericRule).category
    }

    /// `mcp__phone__ReadMemory` → `ReadMemory`; plain names pass through.
    static func bareToolName(_ rawName: String) -> String {
        let parts = rawName.components(separatedBy: "__")
        guard rawName.hasPrefix("mcp__"), parts.count > 2 else { return rawName }
        return parts.dropFirst(2).joined(separator: "__")
    }

    // MARK: - Model-written text

    private static func modelText(_ arguments: [String: RuntimeJSON]) -> String? {
        for key in ["description", "summary", "label"] {
            guard let value = arguments[key]?.stringValue else { continue }
            if !value.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { return value }
        }
        return nil
    }

    /// Trim whitespace, strip a leading `"is "` (Grok-Bot `qDt` style) and
    /// sentence-final punctuation, reject credential-like strings, and cap at
    /// 28 characters for CJK text or 60 characters for Latin text.
    static func cleanedModelText(_ raw: String?) -> String? {
        guard var text = raw?.trimmingCharacters(in: .whitespacesAndNewlines), !text.isEmpty else {
            return nil
        }
        text = text.replacingOccurrences(of: #"\s+"#, with: " ", options: .regularExpression)
        if let range = text.range(of: #"^is\s+"#, options: [.regularExpression, .caseInsensitive]) {
            text.removeSubrange(range)
        }
        let punctuation = CharacterSet(charactersIn: "。！？!?；;，,、.…")
        while let scalar = text.unicodeScalars.last, punctuation.contains(scalar) {
            text.removeLast()
        }
        text = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { return nil }
        if BotActivityEvidence.containsCredential(text) { return nil }
        if let first = text.first, first.isASCII, first.isLetter {
            text = first.uppercased() + text.dropFirst()
        }
        let hasCJK = text.unicodeScalars.contains {
            (0x4E00...0x9FFF).contains($0.value) || (0x3400...0x4DBF).contains($0.value)
        }
        let limit = hasCJK ? 28 : 60
        if text.count > limit { return String(text.prefix(limit - 1)) + "…" }
        return text
    }

    // MARK: - Targets

    private static func targetText(rule: Rule, arguments: [String: RuntimeJSON]) -> String {
        for key in rule.targetKeys {
            guard let value = arguments[key] else { continue }
            if rule.targetArray, case .array(let values) = value {
                if let first = values.compactMap({ $0.stringValue }).first(where: { !$0.isEmpty }) {
                    return shortTarget(first)
                }
                continue
            }
            guard let text = value.stringValue, !text.isEmpty else { continue }
            if rule.targetIsURL, let host = urlHost(text) { return shortTarget(host) }
            return shortTarget(text)
        }
        return ""
    }

    /// The target shown after `·`: the path's last component, or the URL host,
    /// capped at 42 characters like the existing status detail.
    static func shortTarget(_ value: String) -> String {
        let text = value.trimmingCharacters(in: .whitespacesAndNewlines)
        let base = text.components(separatedBy: CharacterSet(charactersIn: "/\\"))
            .filter { !$0.isEmpty }.last ?? text
        return base.count > 42 ? "\(base.prefix(39))…" : base
    }

    static func urlHost(_ value: String) -> String? {
        let trimmed = value.trimmingCharacters(in: .whitespacesAndNewlines)
        let candidate = trimmed.contains("://") ? trimmed : "https://\(trimmed)"
        guard let host = URL(string: candidate)?.host, !host.isEmpty else { return nil }
        return host.hasPrefix("www.") ? String(host.dropFirst(4)) : host
    }

    /// Reviewing text may carry the finished call's target; without one it is
    /// empty so the live line rotates the reviewing phrases.
    static func reviewingText(forToolNamed rawName: String,
                              arguments: [String: RuntimeJSON]) -> String {
        let rule = rules[bareToolName(rawName).lowercased()] ?? genericRule
        guard rule.category != .generic else { return "" }
        let target = targetText(rule: rule, arguments: arguments)
        guard !target.isEmpty else { return "" }
        return "\(primaryPhrase(for: .reviewing)) · \(target)"
    }

    // MARK: - Generic phrases

    /// Bilingual Grok-Bot-aligned thinking & working pools: the pacer reveals
    /// one of these after its quiet window instead of rotating mid-step.
    static let chineseThinkingPool = ["正在仔细思考", "正在琢磨", "正在整理思路"]
    static let englishThinkingPool = ["Thinking it through", "Mulling it over", "Putting it together"]
    static let chineseWorkingPool = ["正在处理", "正在推进中", "马上就好"]
    static let englishWorkingPool = [
        "Working on it", "Making progress", "Getting it done", "Handling it", "Chipping away",
    ]

    /// Deterministically pick a thinking phrase for a turn from its timestamp seed.
    static func thinkingPhrase(english: Bool, seed: Int64) -> String {
        let pool = english ? englishThinkingPool : chineseThinkingPool
        return pool[Int(abs(seed) % Int64(pool.count))]
    }

    /// Phrases used only when the activity has no model description and no
    /// concrete tool target. Thinking/reviewing/generic/replying each have
    /// variants; `waiting` has one fixed phrase and never rotates.
    static func rotationPhrases(for activity: BotActivity) -> [String] {
        guard activity.detail.isEmpty else { return [primaryPhrase(for: activity.category)] }
        switch activity.category {
        case .thinking: return ["思考中…", "整理思绪…", "准备下一步…"]
        case .reviewing: return ["看看结果…", "检查一下…", "整理结论…"]
        case .replying: return ["正在回复…", "组织语言…", "写回复中…"]
        case .waiting: return ["等你确认"]
        case .generic: return ["处理中…", "正在处理…", "马上就好…"]
        default: return [primaryPhrase(for: activity.category)]
        }
    }

    /// First/only phrase for a category; the drawer uses it when the activity
    /// has no concrete detail.
    static func primaryPhrase(for category: BotActivityCategory) -> String {
        switch category {
        case .thinking: return "思考中"
        case .reading: return "在翻文件"
        case .searching: return "在搜内容"
        case .browsing: return "在开网页"
        case .running: return "处理中"
        case .writing: return "在写文件"
        case .memory: return "在翻记忆"
        case .messaging: return "整理回复"
        case .reviewing: return "看看结果"
        case .waiting: return "等你确认"
        case .replying: return "正在回复"
        case .generic: return "处理中"
        }
    }

    // MARK: - Fish work style

    /// The App-only `.lively` working sub-style for a category. `BotFishView`
    /// ignores it unless the lifecycle is `.working`; it never becomes a
    /// lifecycle state or enters the FishDirector schema.
    static func workStyle(for category: BotActivityCategory) -> BotFishWorkStyle {
        switch category {
        case .reading, .memory: return .reading
        case .searching, .browsing: return .searching
        case .running: return .running
        case .writing: return .writing
        case .thinking, .reviewing, .messaging, .waiting, .replying, .generic: return .generic
        }
    }

    // MARK: - 60s suffix

    /// `0` before a full minute, then the whole minutes for the same activity.
    static func sustainedMinutes(for activity: BotActivity, now: Int64) -> Int {
        guard activity.startedAt > 0, now >= activity.startedAt else { return 0 }
        let elapsed = now - activity.startedAt
        guard elapsed >= BotActivityLineState.minuteMillis else { return 0 }
        return max(1, Int(elapsed / BotActivityLineState.minuteMillis))
    }

    /// Append the contract's `· N 分钟` suffix to one activity text. The chat
    /// line and the drawer both call this so the wording cannot drift.
    static func textWithDurationSuffix(_ base: String, for activity: BotActivity,
                                       now: Int64) -> String {
        let minutes = sustainedMinutes(for: activity, now: now)
        guard minutes > 0 else { return base }
        let hasCJK = base.unicodeScalars.contains {
            (0x4E00...0x9FFF).contains($0.value) || (0x3400...0x4DBF).contains($0.value)
        }
        return hasCJK ? "\(base) · \(minutes) 分钟" : "\(base) · \(minutes)m"
    }

    /// The drawer keeps one stable line: the activity detail, or the category's
    /// primary phrase when the model wrote none, plus the duration suffix.
    static func drawerStatusText(for activity: BotActivity, now: Int64) -> String {
        let base = activity.detail.isEmpty ? primaryPhrase(for: activity.category) : activity.detail
        return textWithDurationSuffix(base, for: activity, now: now)
    }
}

/// The one sweeping glint shared by every activity surface: −1 → 1 every 2.2 s,
/// matching the calm asymmetric comet wave (`0% / 25% / 60% / 75% / 100%`).
/// It lives beside the timing machine so the pure phase can be checked by the
/// logic-only test targets; `BotActivityShimmerText` applies it to a mask
/// offset only, never to layout.
enum BotActivitySweep {
    static let period: TimeInterval = 2.2

    static func phase(at date: Date = Date()) -> CGFloat {
        let seconds = date.timeIntervalSinceReferenceDate
        let remainder = seconds.truncatingRemainder(dividingBy: period)
        let fraction = remainder < 0 ? remainder / period + 1 : remainder / period
        return CGFloat(fraction * 2 - 1)
    }
}

/// Timing/selection machine for the one activity line. Each displayed
/// activity is visible for at least 800 ms; newer activities replace each
/// other only as the latest one, and switch when that window closes. Only
/// activities without a concrete detail rotate (every 2.4 s) through the
/// category's generic phrases; the same activity appends `· N 分钟` once it
/// has been running for a full minute.
struct BotActivityLineState: Equatable {
    static let minimumVisibleMillis: Int64 = 800
    static let rotationIntervalMillis: Int64 = 2_400
    static let minuteMillis: Int64 = 60_000

    private(set) var activity: BotActivity?
    private(set) var text = ""
    /// The next time either the pending latest activity becomes visible or
    /// the current text changes; `nil` means no scheduled change.
    private(set) var nextDeadline: Int64?

    private var displayedAt: Int64 = 0
    private var phraseStart = 0
    private var pending: BotActivity?
    private var pendingAt: Int64?
    private var pendingStart = 0

    static var now: Int64 {
        Int64((Date().timeIntervalSince1970 * 1_000).rounded())
    }

    /// Feed the current factory activity. Passing nil hides the line at once
    /// (turn end); a different activity arriving inside the 800 ms window is
    /// remembered as the latest pending one.
    mutating func receive(_ next: BotActivity?, at now: Int64,
                          immediately: Bool = false,
                          randomStart: (Int) -> Int = { count in
                              count <= 1 ? 0 : Int.random(in: 0..<count)
                          }) {
        guard let next else {
            activity = nil
            text = ""
            nextDeadline = nil
            displayedAt = 0
            pending = nil
            pendingAt = nil
            return
        }
        if activity == next {
            // The same phase was projected again; drop an obsolete pending
            // switch and refresh the minute suffix/rotation.
            pending = nil
            pendingAt = nil
            refresh(at: now)
            return
        }
        if immediately || activity == nil || now - displayedAt >= Self.minimumVisibleMillis {
            show(next, at: now, startIndex: Self.startIndex(for: next, randomStart: randomStart))
        } else {
            pending = next
            pendingAt = displayedAt + Self.minimumVisibleMillis
            pendingStart = Self.startIndex(for: next, randomStart: randomStart)
            updateDeadline(now: now)
        }
    }

    /// Advance the clock. Call at `nextDeadline` (or any later time).
    mutating func tick(at now: Int64) {
        if let pending, let pendingAt, now >= pendingAt {
            self.pending = nil
            self.pendingAt = nil
            show(pending, at: now, startIndex: pendingStart)
            return
        }
        refresh(at: now)
    }

    private mutating func show(_ next: BotActivity, at now: Int64, startIndex: Int) {
        activity = next
        displayedAt = now
        phraseStart = startIndex
        pending = nil
        pendingAt = nil
        refresh(at: now)
    }

    private mutating func refresh(at now: Int64) {
        guard let activity else {
            text = ""
            nextDeadline = nil
            return
        }
        var base: String
        if !activity.detail.isEmpty {
            base = activity.detail
        } else {
            let phrases = BotActivityPhrases.rotationPhrases(for: activity)
            if phrases.isEmpty {
                base = BotActivityPhrases.primaryPhrase(for: activity.category)
            } else if phrases.count == 1 {
                base = phrases[0]
            } else {
                let elapsed = max(0, now - displayedAt)
                let step = Int(elapsed / Self.rotationIntervalMillis)
                base = phrases[(phraseStart + step) % phrases.count]
            }
        }
        text = BotActivityPhrases.textWithDurationSuffix(base, for: activity, now: now)
        updateDeadline(now: now)
    }

    private mutating func updateDeadline(now: Int64) {
        var deadlines: [Int64] = []
        if let pendingAt, pending != nil {
            // If the minimum dwell already elapsed (or equals `now`), schedule an
            // immediate next-millisecond wake instead of letting the trailing
            // `> now` filter drop the deadline and strand `pending` forever.
            deadlines.append(max(now + 1, pendingAt))
        }
        if let activity {
            if activity.detail.isEmpty {
                let phrases = BotActivityPhrases.rotationPhrases(for: activity)
                if phrases.count > 1 {
                    let elapsed = max(0, now - displayedAt)
                    let step = elapsed / Self.rotationIntervalMillis
                    deadlines.append(displayedAt + (step + 1) * Self.rotationIntervalMillis)
                }
            }
            if activity.startedAt > 0 {
                deadlines.append(Self.nextMinuteBoundary(for: activity.startedAt, now: now))
            }
        }
        nextDeadline = deadlines.filter { $0 > now }.min()
    }

    private static func startIndex(for activity: BotActivity,
                                   randomStart: (Int) -> Int) -> Int {
        let count = BotActivityPhrases.rotationPhrases(for: activity).count
        guard count > 1 else { return 0 }
        return randomStart(count) % count
    }

    private static func nextMinuteBoundary(for startedAt: Int64, now: Int64) -> Int64 {
        if now < startedAt + minuteMillis { return startedAt + minuteMillis }
        let minutes = (now - startedAt) / minuteMillis
        return startedAt + (minutes + 1) * minuteMillis
    }
}

// MARK: - Bottom activity bubble presentation helpers (kept below line 554 so
// all spec/ui/v1/bot source anchors keep their exact baseline line numbers)

extension BotActivityPhrases {
    /// Generic waiting/thinking/replying placeholders that suppress the text
    /// bubble in the bottom activity row so only the 4-frame animated 大肥鱼
    /// shows when no concrete task phrase, approval, or error notice exists.
    static let suppressedBubblePlaceholders: Set<String> = [
        "等待响应", "等待响应…", "等待响应...",
        "等待模型响应", "等待模型响应…", "等待模型响应...",
        "思考中", "思考中…", "思考中...",
        "正在思考", "正在思考…", "正在思考...",
        "整理思绪", "整理思绪…", "整理思绪...",
        "准备下一步", "准备下一步…", "准备下一步...",
        "正在回复", "正在回复…", "正在回复...",
        "组织语言", "组织语言…", "组织语言...",
        "写回复中", "写回复中…", "写回复中...",
        "正在输入", "正在输入…", "正在输入...",
        "Thinking", "Thinking…", "Thinking...",
        "Replying", "Replying…", "Replying...",
        "Typing", "Typing…", "Typing...",
    ]

    /// Split a trailing ` · N 分钟` duration suffix from the main phrase so
    /// the UI can render the timer in static tabular digits without shimmer or
    /// ellipsis truncation.
    static func splitDurationSuffix(_ text: String) -> (body: String, suffix: String?) {
        guard let range = text.range(of: " · ", options: .backwards) else {
            return (text, nil)
        }
        let tail = String(text[range.lowerBound...])
        let afterDot = text[range.upperBound...]
        if afterDot.hasSuffix(" 分钟"),
           !afterDot.dropLast(3).isEmpty,
           afterDot.dropLast(3).allSatisfy(\.isNumber) {
            return (String(text[..<range.lowerBound]), tail)
        }
        if afterDot.hasSuffix("m"),
           !afterDot.dropLast(1).isEmpty,
           afterDot.dropLast(1).allSatisfy(\.isNumber) {
            return (String(text[..<range.lowerBound]), tail)
        }
        return (text, nil)
    }

    static func shouldSuppressActivityBubble(text: String,
                                             category: BotActivityCategory? = nil,
                                             problem: Bool = false) -> Bool {
        if problem { return false }
        let body = splitDurationSuffix(text).body
            .trimmingCharacters(in: .whitespacesAndNewlines)
        if body.isEmpty { return true }
        if suppressedBubblePlaceholders.contains(body) { return true }
        if category == .thinking || category == .replying {
            let stripped = body.trimmingCharacters(in: CharacterSet(charactersIn: ".…"))
            if suppressedBubblePlaceholders.contains(stripped) { return true }
        }
        return false
    }

    /// Resolve the text shown inside `BotActivityBubble`. Error notices
    /// (`problem == true`) always render verbatim; during normal active phases,
    /// empty or generic waiting/thinking/replying placeholders resolve to `""`
    /// so the bubble hides and only the animated 大肥鱼 remains visible.
    static func bubbleDisplayText(for text: String,
                                  category: BotActivityCategory? = nil,
                                  problem: Bool) -> String {
        shouldSuppressActivityBubble(text: text, category: category, problem: problem) ? "" : text
    }

    /// Only suppress generic streaming-reply placeholders once assistant text is
    /// visibly streaming in the transcript. Thinking, waiting, reviewing and
    /// code-writing phases stay visible so the pacer's quiet window decides when
    /// they appear instead of hiding them for the whole step.
    private static let suppressedReplyPlaceholders: Set<String> = [
        "正在回复", "正在回复…", "正在回复...", "组织语言", "组织语言…", "写回复中", "写回复中…",
        "正在输入", "正在输入…", "正在输入...",
        "Replying", "Replying…", "Replying...", "Typing", "Typing…", "Typing...",
    ]

    /// Resolve the text the pacer may reveal. Error notices (`problem == true`)
    /// always render verbatim; a generic streaming-reply placeholder resolves to
    /// `""` because the transcript already shows the streaming answer.
    static func bubbleDisplayText(for text: String, problem: Bool) -> String {
        if problem { return text }
        let body = splitDurationSuffix(text).body
            .trimmingCharacters(in: .whitespacesAndNewlines)
        guard !body.isEmpty, !suppressedReplyPlaceholders.contains(body) else {
            return ""
        }
        return text
    }
}

/// Grok-Bot-parity pacing state machine for the live chat activity bubble above
/// the composer:
/// - Semantic same-step dedup (same category + base text preserves dwell & 60s timer)
/// - 800ms minimum dwell + single-slot latest-wins queue
/// - 800ms gap hold when a concrete step briefly drops to nil or a generic
///   thinking/working phrase while the turn is still active
/// - Pre-reveal quiet window: pure thinking 2,500ms, generic working 5,000ms;
///   concrete tool / SetStatus / reviewing / waiting / problem reveal at 0ms
/// - 220ms exit freeze so the fade-out keeps the last visible sentence
/// - No 2.4s mid-step rotation; one earliest wake deadline
struct BotActivityPacer: Equatable {
    static let minimumDwellMillis: Int64 = 800
    static let gapHoldMillis: Int64 = 800
    static let thinkingQuietMillis: Int64 = 2_500
    static let genericQuietMillis: Int64 = 5_000
    static let exitFreezeMillis: Int64 = 220
    static let minuteMillis: Int64 = 60_000

    private static let genericThinkingBodies: Set<String> = [
        "", "思考中", "思考中…", "正在思考", "正在思考…", "整理思绪", "整理思绪…",
        "准备下一步", "准备下一步…",
        "正在仔细思考", "正在仔细思考…", "正在琢磨", "正在琢磨…", "正在整理思路", "正在整理思路…",
        "Thinking", "Thinking…", "Thinking it through", "Mulling it over", "Putting it together",
    ]
    private static let genericWorkingBodies: Set<String> = [
        "", "等待响应", "处理中", "处理中…", "正在处理", "正在处理…", "正在推进中", "正在推进中…",
        "马上就好", "马上就好…",
        "Working", "Working…", "Working on it", "Making progress", "Getting it done",
        "Handling it", "Chipping away",
    ]

    private(set) var shown: BotActivity?
    /// Formatted display text (including the duration suffix when >= 60s); stays
    /// frozen during the 220ms exit window so the opacity fade never flashes empty.
    private(set) var displayText: String = ""
    /// Whether the bubble should be visible right now (false during the quiet
    /// window and the exit fade).
    private(set) var isVisible: Bool = false
    /// Whether the pacer is holding the last sentence during the 220ms exit fade.
    private(set) var isExiting: Bool = false
    /// Single earliest future timestamp at which `tick(at:)` must run.
    private(set) var nextDeadline: Int64?

    private var turnStartedAt: Int64?
    private var displayedAt: Int64 = 0
    private var stepStartedAt: Int64 = 0
    private var queued: BotActivity?
    private var gapHoldUntil: Int64?
    private var pendingGapFallback: BotActivity?
    private var exitUntil: Int64?
    private var currentUrgent = false
    private var currentProblem = false

    mutating func receive(
        _ rawNext: BotActivity?,
        turnActive: Bool,
        urgent: Bool = false,
        problem: Bool = false,
        at now: Int64
    ) {
        currentUrgent = urgent
        currentProblem = problem
        let effectiveNext: BotActivity? = rawNext.flatMap { candidate in
            if problem || urgent { return candidate }
            let resolved = Self.baseText(for: candidate)
            return BotActivityPhrases.bubbleDisplayText(for: resolved, problem: false).isEmpty
                ? nil : candidate
        }

        // Urgent (problem or waiting for the user) bypasses dwell, gap hold and
        // the quiet window.
        if problem || urgent, let next = effectiveNext {
            exitUntil = nil
            isExiting = false
            gapHoldUntil = nil
            pendingGapFallback = nil
            queued = nil
            if turnStartedAt == nil { turnStartedAt = now }
            commitShown(next, at: now, preserveTimer: Self.isSameStep(shown, next))
            recompute(at: now, urgent: true, problem: problem)
            return
        }

        if effectiveNext == nil {
            if turnActive, let current = shown, Self.isConcrete(current), !isExiting {
                // Brief gap between two concrete steps while the turn is active.
                queued = nil
                pendingGapFallback = nil
                if gapHoldUntil == nil { gapHoldUntil = now + Self.gapHoldMillis }
                if let holdUntil = gapHoldUntil, now < holdUntil {
                    recompute(at: now, urgent: false, problem: false)
                    return
                }
            }
            gapHoldUntil = nil
            pendingGapFallback = nil
            queued = nil
            enterExitOrIdle(at: now, turnActive: turnActive)
            return
        }

        guard let next = effectiveNext else { return }

        if isExiting {
            isExiting = false
            exitUntil = nil
        }

        if turnStartedAt == nil {
            turnStartedAt = next.startedAt > 0 ? min(now, next.startedAt) : now
        } else if next.startedAt > 0, let existing = turnStartedAt, next.startedAt < existing {
            turnStartedAt = next.startedAt
        }

        // Same semantic step: update in place without resetting dwell or the
        // 60s timer.
        if Self.isSameStep(shown, next) {
            gapHoldUntil = nil
            pendingGapFallback = nil
            queued = nil
            shown = next
            recompute(at: now, urgent: false, problem: false)
            return
        }

        // Gap hold: a concrete step replaced by a generic phrase while the turn
        // is still active keeps the concrete sentence for 800ms.
        if turnActive, let current = shown, Self.isConcrete(current), !Self.isConcrete(next) {
            queued = nil
            pendingGapFallback = next
            if gapHoldUntil == nil { gapHoldUntil = now + Self.gapHoldMillis }
            if let holdUntil = gapHoldUntil, now < holdUntil {
                recompute(at: now, urgent: false, problem: false)
                return
            }
            gapHoldUntil = nil
            pendingGapFallback = nil
        } else {
            gapHoldUntil = nil
            pendingGapFallback = nil
        }

        // Commit now when nothing is shown, when the shown step is still inside
        // its invisible quiet window and a concrete step arrives, or once the
        // minimum dwell has elapsed.
        let currentlyQuiet = shown != nil && !isVisible
        let canCommitNow = shown == nil
            || (currentlyQuiet && Self.isConcrete(next))
            || (now - displayedAt >= Self.minimumDwellMillis)

        if canCommitNow {
            queued = nil
            commitShown(next, at: now, preserveTimer: false)
        } else {
            queued = next
        }
        recompute(at: now, urgent: false, problem: false)
    }

    mutating func tick(at now: Int64) {
        if let exit = exitUntil, now >= exit {
            resetToIdle()
            return
        }
        if let holdUntil = gapHoldUntil, now >= holdUntil {
            gapHoldUntil = nil
            let fallback = pendingGapFallback
            pendingGapFallback = nil
            if let fallback {
                commitShown(fallback, at: now, preserveTimer: false)
            } else {
                enterExitOrIdle(at: now, turnActive: false)
                return
            }
        }
        if let queued, now - displayedAt >= Self.minimumDwellMillis {
            self.queued = nil
            commitShown(queued, at: now, preserveTimer: false)
        }
        recompute(at: now, urgent: currentUrgent, problem: currentProblem)
    }

    private mutating func commitShown(_ next: BotActivity, at now: Int64, preserveTimer: Bool) {
        shown = next
        if !preserveTimer {
            displayedAt = now
            stepStartedAt = next.startedAt > 0 ? next.startedAt : now
        }
    }

    private mutating func enterExitOrIdle(at now: Int64, turnActive: Bool) {
        if isVisible && !displayText.isEmpty {
            isExiting = true
            isVisible = false
            exitUntil = now + Self.exitFreezeMillis
            nextDeadline = exitUntil
        } else if isExiting, let exit = exitUntil, now < exit {
            isVisible = false
            nextDeadline = exit
        } else {
            resetToIdle(keepTurnStart: turnActive)
        }
    }

    private mutating func resetToIdle(keepTurnStart: Bool = false) {
        shown = nil
        displayText = ""
        isVisible = false
        isExiting = false
        nextDeadline = nil
        displayedAt = 0
        stepStartedAt = 0
        queued = nil
        gapHoldUntil = nil
        pendingGapFallback = nil
        exitUntil = nil
        currentUrgent = false
        currentProblem = false
        if !keepTurnStart { turnStartedAt = nil }
    }

    private mutating func recompute(at now: Int64, urgent: Bool, problem: Bool) {
        guard let current = shown else {
            if !isExiting {
                displayText = ""
                isVisible = false
                nextDeadline = nil
            }
            return
        }

        let quietMs = (urgent || problem) ? nil : Self.quietWindowMillis(for: current)
        let origin = turnStartedAt ?? displayedAt
        let quietUntil = quietMs.map { origin + $0 }
        let inQuiet = quietUntil.map { now < $0 } ?? false

        if inQuiet {
            isVisible = false
            displayText = ""
        } else {
            isVisible = true
            let base = Self.baseText(for: current)
            let timerActivity = BotActivity(
                status: current.status,
                detail: current.detail,
                category: current.category,
                startedAt: stepStartedAt
            )
            displayText = BotActivityPhrases.textWithDurationSuffix(base, for: timerActivity, now: now)
        }

        var deadlines: [Int64] = []
        if let quietUntil, quietUntil > now { deadlines.append(quietUntil) }
        if let holdUntil = gapHoldUntil, holdUntil > now { deadlines.append(holdUntil) }
        if queued != nil {
            // Never let the `> now` filter drop a due queued item to nil, which
            // would stop the clock loop and leave the previous step on screen.
            deadlines.append(max(now + 1, displayedAt + Self.minimumDwellMillis))
        }
        if !inQuiet, stepStartedAt > 0 {
            let elapsed = max(0, now - stepStartedAt)
            let nextMin = (elapsed / Self.minuteMillis) + 1
            deadlines.append(stepStartedAt + nextMin * Self.minuteMillis)
        }
        if let exit = exitUntil, exit > now { deadlines.append(exit) }
        nextDeadline = deadlines.filter { $0 > now }.min()
    }

    static func baseText(for activity: BotActivity) -> String {
        let trimmed = activity.detail.trimmingCharacters(in: .whitespacesAndNewlines)
        if !trimmed.isEmpty { return trimmed }
        return BotActivityPhrases.primaryPhrase(for: activity.category)
    }

    static func isSameStep(_ left: BotActivity?, _ right: BotActivity?) -> Bool {
        guard let left, let right else { return left == nil && right == nil }
        return left.category == right.category && baseText(for: left) == baseText(for: right)
    }

    static func quietWindowMillis(for activity: BotActivity) -> Int64? {
        if activity.status == .toolRunning { return nil }
        if activity.category == .waiting || activity.category == .reviewing { return nil }
        let base = baseText(for: activity)
        if activity.category == .thinking, genericThinkingBodies.contains(base) {
            return thinkingQuietMillis
        }
        if activity.category == .generic, genericWorkingBodies.contains(base) {
            return genericQuietMillis
        }
        return nil
    }

    static func isConcrete(_ activity: BotActivity) -> Bool {
        quietWindowMillis(for: activity) == nil && activity.category != .replying
    }
}

extension BotActivitySweep {
    /// Seamless comet offset multiplier `(-1.5 + 2.0 * u)` (`phase - 0.5`) for
    /// a `2 * W` gradient band whose active stops lie inside `[0.25, 0.75]`.
    /// At both `u = 0` (`-1.5 * W`) and `u = 1` (`+0.5 * W`), the active band
    /// sits strictly outside `[0, W]`, guaranteeing zero wrap jump.
    static func cometOffsetMultiplier(at date: Date = Date()) -> CGFloat {
        phase(at: date) - 0.5
    }
}
