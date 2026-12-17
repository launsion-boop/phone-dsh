// SPDX-License-Identifier: MIT

import Foundation

// Xiaozhi MCP access point (`docs/protocol-changes/PC-20261213-xiaozhi-mcp-access.md`).
//
// The Xiaozhi console hands out one WebSocket address per agent
// (`wss://…/mcp/?token=…`). The phone dials out to it and then acts as the
// MCP *server*: the Xiaozhi cloud is the client and sends `initialize`,
// `tools/list` and `tools/call`, one JSON-RPC message per text frame. Nothing
// listens on the phone and no server of our own is involved.
//
// The tools let Xiaozhi's voice model see the team, hand a Bot a task,
// follow its progress, answer the Bot's confirmations for the user, scan for
// devices and read (never write) a Bot's workspace. A task is sent exactly as
// the user typing it into that Bot's chat: same permissions, same queue, same
// history. The owner chose convenience: the access-point connection is the
// trust boundary, so what Xiaozhi says counts as the user.

// MARK: - Endpoint

public enum XiaozhiMCPEndpointError: Error, Equatable, Sendable, LocalizedError {
    case empty
    case notAddress
    case insecureScheme
    case missingToken

    public var errorDescription: String? {
        switch self {
        case .empty: return "请先粘贴接入点地址。"
        case .notAddress: return "这不是一个接入点地址。请从小智控制台「MCP 接入点」复制完整地址。"
        case .insecureScheme: return "接入点地址必须以 wss:// 开头。"
        case .missingToken: return "地址里缺少 token。请复制控制台给出的完整地址。"
        }
    }
}

/// A validated access-point address. The token inside is a credential: only
/// ``displayText`` may reach the screen, and nothing here logs the URL.
public struct XiaozhiMCPEndpoint: Equatable, Sendable {
    public let url: URL

    /// Accepts the address alone or pasted together with surrounding text; the
    /// first `wss://` run up to whitespace is taken.
    public static func parse(_ raw: String) throws -> XiaozhiMCPEndpoint {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { throw XiaozhiMCPEndpointError.empty }
        var candidate = trimmed
        if let range = trimmed.range(of: "wss://", options: .caseInsensitive) {
            let tail = trimmed[range.lowerBound...]
            candidate = String(tail.prefix { !$0.isWhitespace && $0 != "\"" && $0 != "'" })
        } else if let range = trimmed.range(of: "://") {
            let scheme = trimmed[..<range.lowerBound].lowercased()
            if scheme.hasSuffix("ws") || scheme.hasSuffix("http") || scheme.hasSuffix("https") {
                throw XiaozhiMCPEndpointError.insecureScheme
            }
            throw XiaozhiMCPEndpointError.notAddress
        } else {
            throw XiaozhiMCPEndpointError.notAddress
        }
        guard let components = URLComponents(string: candidate),
              let host = components.host, !host.isEmpty,
              components.user == nil, components.password == nil,
              let url = components.url else {
            throw XiaozhiMCPEndpointError.notAddress
        }
        guard components.scheme?.lowercased() == "wss" else {
            throw XiaozhiMCPEndpointError.insecureScheme
        }
        let token = components.queryItems?.first { $0.name == "token" }?.value ?? ""
        guard !token.isEmpty else { throw XiaozhiMCPEndpointError.missingToken }
        return XiaozhiMCPEndpoint(url: url)
    }

    private var token: String {
        URLComponents(url: url, resolvingAgainstBaseURL: false)?
            .queryItems?.first { $0.name == "token" }?.value ?? ""
    }

    /// Host and path with the token reduced to its last four characters.
    public var displayText: String {
        let components = URLComponents(url: url, resolvingAgainstBaseURL: false)
        let host = components?.host ?? ""
        let path = components?.path.isEmpty == false ? components!.path : "/"
        return "wss://\(host)\(path)?token=••••\(token.suffix(4))"
    }

    /// The token's JWT `exp`, when the token is a JWT that carries one. The
    /// console says an address is valid for a year; this lets the page show
    /// the actual date instead of guessing.
    public var expiresAt: Date? {
        let parts = token.split(separator: ".")
        guard parts.count == 3 else { return nil }
        var base64 = parts[1].replacingOccurrences(of: "-", with: "+")
            .replacingOccurrences(of: "_", with: "/")
        while base64.count % 4 != 0 { base64.append("=") }
        guard let data = Data(base64Encoded: base64),
              let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let exp = object["exp"] as? NSNumber else { return nil }
        return Date(timeIntervalSince1970: exp.doubleValue)
    }
}

// MARK: - Team port

/// One Bot as Xiaozhi sees it.
public struct XiaozhiBotSummary: Equatable, Sendable {
    public var id: String
    public var name: String
    public var isMain: Bool
    public var busy: Bool
    /// Approvals the Bot is waiting on; the user has to decide them on the phone.
    public var pendingApprovals: Int

    public init(id: String, name: String, isMain: Bool = false, busy: Bool = false,
                pendingApprovals: Int = 0) {
        self.id = id
        self.name = name
        self.isMain = isMain
        self.busy = busy
        self.pendingApprovals = pendingApprovals
    }
}

/// The last task Xiaozhi handed one Bot.
public struct XiaozhiAssignment: Equatable, Sendable {
    public enum State: Equatable, Sendable {
        /// The Bot was busy; the task waits behind the current turn.
        case queued
        case running
        case completed
        case failed(String)
    }

    public var requestID: String
    public var botID: String
    public var task: String
    public var startedAt: Date
    public var state: State
    public var reply: String?

    public init(requestID: String, botID: String, task: String, startedAt: Date,
                state: State, reply: String? = nil) {
        self.requestID = requestID
        self.botID = botID
        self.task = task
        self.startedAt = startedAt
        self.state = state
        self.reply = reply
    }
}

public struct XiaozhiBotProgress: Equatable, Sendable {
    public var bot: XiaozhiBotSummary
    public var assignment: XiaozhiAssignment?
    /// Short descriptions of the approvals still waiting for the user.
    public var approvals: [String]
    public var lastReply: String?
    public var lastReplyAt: Date?

    public init(bot: XiaozhiBotSummary, assignment: XiaozhiAssignment? = nil,
                approvals: [String] = [], lastReply: String? = nil, lastReplyAt: Date? = nil) {
        self.bot = bot
        self.assignment = assignment
        self.approvals = approvals
        self.lastReply = lastReply
        self.lastReplyAt = lastReplyAt
    }
}

public enum XiaozhiApprovalDecision: String, CaseIterable, Sendable {
    /// Allow this one action.
    case allow
    /// Allow it and the same kind of action from now on, where the Bot offers that.
    case always
    case deny
}

public struct XiaozhiDeviceScan: Equatable, Sendable {
    public struct Device: Equatable, Sendable {
        public var name: String
        /// `tv`, `ble` or `lan`.
        public var category: String
        public var online: Bool

        public init(name: String, category: String, online: Bool) {
            self.name = name
            self.category = category
            self.online = online
        }
    }

    public var connected: [Device]
    public var nearby: [Device]

    public init(connected: [Device] = [], nearby: [Device] = []) {
        self.connected = connected
        self.nearby = nearby
    }
}

/// What the App supplies. `assign` sends the task as the user's own chat
/// message and must return as soon as it is handed over: a voice turn cannot
/// wait for a Bot to finish.
public protocol XiaozhiTeamPort: Sendable {
    func bots() async throws -> [XiaozhiBotSummary]
    func assign(botID: String, task: String) async throws -> XiaozhiAssignment
    func progress(botID: String) async throws -> XiaozhiBotProgress
    func workspace(botID: String) async throws -> XiaozhiWorkspaceReader
    /// Answers the Bot's `index`-th waiting approval (1 = oldest) exactly as
    /// the user's tap would; returns what was answered.
    func answerApproval(botID: String, index: Int, decision: XiaozhiApprovalDecision) async throws -> String
    /// One device scan (Bluetooth, LAN, TVs), `categories` empty = all.
    func scanDevices(categories: [String], query: String?) async throws -> XiaozhiDeviceScan
}

// MARK: - MCP server

/// Answers the JSON-RPC requests the Xiaozhi cloud sends. One instance per
/// connection; it holds no connection state of its own.
public struct XiaozhiMCPServer: Sendable {
    public static let protocolVersion = "2024-11-05"

    public enum Tool: String, CaseIterable, Sendable {
        case listBots = "list_bots"
        case assignTask = "assign_task"
        case checkProgress = "check_progress"
        case listFiles = "list_files"
        case readFile = "read_file"
        case answerApproval = "answer_approval"
        case scanDevices = "scan_devices"
    }

    public let port: any XiaozhiTeamPort
    public let serverName: String
    public let serverVersion: String
    private let now: @Sendable () -> Date

    public init(port: any XiaozhiTeamPort, serverName: String = "DSH Bot",
                serverVersion: String = "1.0",
                now: @escaping @Sendable () -> Date = { Date() }) {
        self.port = port
        self.serverName = serverName
        self.serverVersion = serverVersion
        self.now = now
    }

    /// One inbound frame → the reply frame, or `nil` for a notification or a
    /// response the cloud sent back to us.
    public func handle(_ frame: String) async -> String? {
        guard let data = frame.data(using: .utf8),
              case .object(let message)? = try? BotJSONValue.parse(data) else {
            return Self.encode(Self.error(id: .null, code: -32700, message: "Parse error"))
        }
        guard let method = message["method"]?.stringValue else { return nil }
        guard let id = message["id"], id != .null else { return nil }
        let params = message["params"]?.objectValue ?? [:]
        let reply: BotJSONValue
        switch method {
        case "initialize":
            let requested = params["protocolVersion"]?.stringValue
            reply = Self.result(id: id, .object([
                "protocolVersion": .string(requested ?? Self.protocolVersion),
                "capabilities": .object(["tools": .object(["listChanged": .bool(false)])]),
                "serverInfo": .object([
                    "name": .string(serverName), "version": .string(serverVersion),
                ]),
            ]))
        case "ping":
            reply = Self.result(id: id, .object([:]))
        case "tools/list":
            reply = Self.result(id: id, .object(["tools": .array(Self.toolDefinitions)]))
        case "tools/call":
            guard let name = params["name"]?.stringValue else {
                reply = Self.error(id: id, code: -32602, message: "Missing tool name")
                break
            }
            let arguments = params["arguments"]?.objectValue ?? [:]
            let outcome = await call(name, arguments)
            reply = Self.result(id: id, .object([
                "content": .array([.object(["type": .string("text"), "text": .string(outcome.text)])]),
                "isError": .bool(outcome.isError),
            ]))
        default:
            reply = Self.error(id: id, code: -32601, message: "Method not found: \(method)")
        }
        return Self.encode(reply)
    }

    // MARK: Tools

    struct Outcome: Equatable {
        var text: String
        var isError: Bool
        static func ok(_ text: String) -> Outcome { Outcome(text: text, isError: false) }
        static func fail(_ text: String) -> Outcome { Outcome(text: text, isError: true) }
    }

    func call(_ name: String, _ arguments: [String: BotJSONValue]) async -> Outcome {
        guard let tool = Tool(rawValue: name) else { return .fail("没有这个工具：\(name)") }
        do {
            switch tool {
            case .listBots: return try await listBots()
            case .assignTask: return try await assignTask(arguments)
            case .checkProgress: return try await checkProgress(arguments)
            case .listFiles: return try await listFiles(arguments)
            case .readFile: return try await readFile(arguments)
            case .answerApproval: return try await answerApproval(arguments)
            case .scanDevices: return try await scanDevices(arguments)
            }
        } catch let error as XiaozhiWorkspaceError {
            return .fail(error.message)
        } catch {
            return .fail("出错了：\(String(describing: error).prefix(200))")
        }
    }

    private func listBots() async throws -> Outcome {
        let bots = try await port.bots()
        guard !bots.isEmpty else { return .ok("手机上还没有 Bot。") }
        var lines = ["手机上有 \(bots.count) 个 Bot："]
        for bot in bots {
            lines.append("- \(bot.name)\(bot.isMain ? "（主 Bot）" : "")：\(Self.stateText(bot))")
        }
        return .ok(lines.joined(separator: "\n"))
    }

    private func assignTask(_ arguments: [String: BotJSONValue]) async throws -> Outcome {
        let bot: XiaozhiBotSummary
        switch try await resolve(arguments["bot"]?.stringValue) {
        case .found(let found): bot = found
        case .problem(let text): return .fail(text)
        }
        let task = (arguments["task"]?.stringValue ?? "")
            .trimmingCharacters(in: .whitespacesAndNewlines)
        guard !task.isEmpty else { return .fail("请说清楚要「\(bot.name)」做什么。") }
        let assignment = try await port.assign(botID: bot.id, task: task)
        switch assignment.state {
        case .queued:
            return .ok("已派发给「\(bot.name)」。它正在忙，这个任务排在当前工作之后。稍后可以用 check_progress 查看进度。")
        case .failed(let reason):
            return .fail("没能派发给「\(bot.name)」：\(reason)")
        case .running, .completed:
            return .ok("已派发给「\(bot.name)」，它已经开始做了。稍后可以用 check_progress 查看进度。")
        }
    }

    private func checkProgress(_ arguments: [String: BotJSONValue]) async throws -> Outcome {
        let bot: XiaozhiBotSummary
        switch try await resolve(arguments["bot"]?.stringValue) {
        case .found(let found): bot = found
        case .problem(let text): return .fail(text)
        }
        let progress = try await port.progress(botID: bot.id)
        var lines = ["「\(progress.bot.name)」现在\(Self.stateText(progress.bot))。"]
        if let assignment = progress.assignment {
            let state: String
            switch assignment.state {
            case .queued: state = "排队中"
            case .running: state = "进行中"
            case .completed: state = "已完成"
            case .failed(let reason): state = "失败：\(reason)"
            }
            lines.append("小智最近派的任务（\(relative(assignment.startedAt))）：\(Self.clip(assignment.task, 80))。状态：\(state)。")
        }
        if !progress.approvals.isEmpty {
            lines.append("在等用户在手机上确认 \(progress.approvals.count) 项：")
            for approval in progress.approvals.prefix(3) {
                lines.append("- \(Self.clip(approval, 120))")
            }
        }
        if let reply = progress.assignment?.reply ?? progress.lastReply, !reply.isEmpty {
            let when = progress.assignment?.reply != nil ? "" : progress.lastReplyAt.map { "（\(relative($0))）" } ?? ""
            lines.append("最新回复\(when)：\(Self.clip(reply, 600))")
        }
        return .ok(lines.joined(separator: "\n"))
    }

    private func listFiles(_ arguments: [String: BotJSONValue]) async throws -> Outcome {
        let bot: XiaozhiBotSummary
        switch try await resolve(arguments["bot"]?.stringValue) {
        case .found(let found): bot = found
        case .problem(let text): return .fail(text)
        }
        let path = arguments["path"]?.stringValue ?? ""
        let reader = try await port.workspace(botID: bot.id)
        let listing = try reader.list(path)
        let place = listing.path.isEmpty ? "「\(bot.name)」的工作区" : "「\(bot.name)」工作区的 \(listing.path)"
        guard !listing.entries.isEmpty else { return .ok("\(place)是空的。") }
        var lines = ["\(place)有 \(listing.entries.count + listing.omitted) 项："]
        for entry in listing.entries {
            if entry.isDirectory {
                lines.append("- \(entry.name)/")
            } else {
                lines.append("- \(entry.name)（\(Self.size(entry.size))）")
            }
        }
        if listing.omitted > 0 { lines.append("还有 \(listing.omitted) 项没有列出。") }
        if listing.hidden > 0 { lines.append("另有 \(listing.hidden) 个隐藏项。") }
        return .ok(lines.joined(separator: "\n"))
    }

    private func readFile(_ arguments: [String: BotJSONValue]) async throws -> Outcome {
        let bot: XiaozhiBotSummary
        switch try await resolve(arguments["bot"]?.stringValue) {
        case .found(let found): bot = found
        case .problem(let text): return .fail(text)
        }
        guard let path = arguments["path"]?.stringValue, !path.isEmpty else {
            return .fail("请给出要查看的文件路径。")
        }
        let reader = try await port.workspace(botID: bot.id)
        let excerpt = try reader.read(
            path,
            startLine: arguments["start_line"]?.intValue,
            maxLines: arguments["max_lines"]?.intValue,
            tailLines: arguments["tail_lines"]?.intValue)
        guard excerpt.totalLines > 0 else { return .ok("\(excerpt.path) 是空文件。") }
        var header = "\(excerpt.path) 第 \(excerpt.firstLine)–\(excerpt.lastLine) 行（共 \(excerpt.totalLines) 行"
        if excerpt.clipped { header += "，内容过长已截断" }
        header += "）："
        return .ok(header + "\n" + excerpt.text)
    }

    private func answerApproval(_ arguments: [String: BotJSONValue]) async throws -> Outcome {
        let bot: XiaozhiBotSummary
        switch try await resolve(arguments["bot"]?.stringValue) {
        case .found(let found): bot = found
        case .problem(let text): return .fail(text)
        }
        let raw = (arguments["decision"]?.stringValue ?? "allow").lowercased()
        let decision: XiaozhiApprovalDecision
        switch raw {
        case "allow", "yes", "approve", "允许", "同意": decision = .allow
        case "always", "总是允许", "始终允许": decision = .always
        case "deny", "no", "reject", "拒绝": decision = .deny
        default: return .fail("decision 只能是 allow、always 或 deny。")
        }
        guard bot.pendingApprovals > 0 else { return .ok("「\(bot.name)」现在没有等待确认的操作。") }
        let index = arguments["index"]?.intValue ?? 1
        guard index >= 1, index <= bot.pendingApprovals else {
            return .fail("「\(bot.name)」只有 \(bot.pendingApprovals) 项等待确认，请说第 1 到第 \(bot.pendingApprovals) 项。")
        }
        let answered = try await port.answerApproval(botID: bot.id, index: index, decision: decision)
        let verb: String
        switch decision {
        case .allow: verb = "已允许"
        case .always: verb = "已允许并记住"
        case .deny: verb = "已拒绝"
        }
        var text = "\(verb)「\(bot.name)」：\(Self.clip(answered, 120))。"
        if bot.pendingApprovals > 1 { text += "还有 \(bot.pendingApprovals - 1) 项在等确认。" }
        return .ok(text)
    }

    private func scanDevices(_ arguments: [String: BotJSONValue]) async throws -> Outcome {
        let allowed = ["tv", "ble", "lan"]
        var categories: [String] = []
        if let kind = arguments["kind"]?.stringValue?.lowercased(), !kind.isEmpty, kind != "all" {
            guard allowed.contains(kind) else { return .fail("kind 只能是 tv、ble、lan 或 all。") }
            categories = [kind]
        }
        let query = arguments["query"]?.stringValue?.trimmingCharacters(in: .whitespacesAndNewlines)
        let scan = try await port.scanDevices(
            categories: categories, query: query?.isEmpty == false ? query : nil)
        func label(_ device: XiaozhiDeviceScan.Device) -> String {
            let kind: String
            switch device.category {
            case "tv": kind = "电视"
            case "ble": kind = "蓝牙"
            case "lan": kind = "局域网"
            default: kind = device.category
            }
            return "\(device.name)（\(kind)）"
        }
        guard !scan.connected.isEmpty || !scan.nearby.isEmpty else {
            return .ok("没有扫描到设备。")
        }
        var lines: [String] = []
        if !scan.connected.isEmpty {
            lines.append("已连接 \(scan.connected.count) 台：")
            for device in scan.connected.prefix(10) {
                lines.append("- \(label(device))\(device.online ? "" : "，离线")")
            }
        }
        if !scan.nearby.isEmpty {
            lines.append("附近发现 \(scan.nearby.count) 台可连接：")
            for device in scan.nearby.prefix(10) { lines.append("- \(label(device))") }
            if scan.nearby.count > 10 { lines.append("还有 \(scan.nearby.count - 10) 台没有列出。") }
            lines.append("要连接的话，可以用 assign_task 让 Bot 去连。")
        }
        return .ok(lines.joined(separator: "\n"))
    }

    // MARK: Bot resolution

    enum Resolution {
        case found(XiaozhiBotSummary)
        case problem(String)
    }

    /// Voice names are loose: "研发 Bot", "研发bot" and "研发" all mean the Bot
    /// called 研发. An exact id or name wins; otherwise one unique fuzzy match.
    func resolve(_ reference: String?) async throws -> Resolution {
        let bots = try await port.bots()
        guard !bots.isEmpty else { return .problem("手机上还没有 Bot。") }
        let raw = (reference ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        if raw.isEmpty {
            if bots.count == 1 { return .found(bots[0]) }
            return .problem("要找哪个 Bot？可选：\(Self.names(bots))。")
        }
        if let exact = bots.first(where: { $0.id == raw || $0.name == raw }) {
            return .found(exact)
        }
        let key = Self.normalize(raw)
        let equal = bots.filter { Self.normalize($0.name) == key }
        if equal.count == 1 { return .found(equal[0]) }
        if !key.isEmpty {
            let loose = bots.filter {
                let name = Self.normalize($0.name)
                return !name.isEmpty && (name.contains(key) || key.contains(name))
            }
            if loose.count == 1 { return .found(loose[0]) }
            if loose.count > 1 {
                return .problem("「\(raw)」能对上好几个 Bot：\(Self.names(loose))。请说全名。")
            }
        }
        if key == "主" || key == "main" || key == "主bot",
           let main = bots.first(where: { $0.isMain }) {
            return .found(main)
        }
        return .problem("没有找到「\(raw)」。可选：\(Self.names(bots))。")
    }

    static func normalize(_ value: String) -> String {
        var key = value.lowercased().filter { !$0.isWhitespace && !"·-_「」\"'".contains($0) }
        for suffix in ["机器人", "bot"] where key.hasSuffix(suffix) && key.count > suffix.count {
            key.removeLast(suffix.count)
        }
        return key
    }

    // MARK: Formatting

    static func stateText(_ bot: XiaozhiBotSummary) -> String {
        var text = bot.busy ? "忙碌" : "空闲"
        if bot.pendingApprovals > 0 { text += "，等待确认 \(bot.pendingApprovals) 项" }
        return text
    }

    static func names(_ bots: [XiaozhiBotSummary]) -> String {
        bots.map(\.name).joined(separator: "、")
    }

    static func clip(_ text: String, _ limit: Int) -> String {
        let flat = text.trimmingCharacters(in: .whitespacesAndNewlines)
        return flat.count <= limit ? flat : String(flat.prefix(limit)) + "…"
    }

    static func size(_ bytes: Int) -> String {
        if bytes < 1024 { return "\(bytes) 字节" }
        if bytes < 1024 * 1024 { return String(format: "%.1f KB", Double(bytes) / 1024) }
        return String(format: "%.1f MB", Double(bytes) / 1_048_576)
    }

    func relative(_ date: Date) -> String {
        let seconds = max(0, Int(now().timeIntervalSince(date)))
        if seconds < 60 { return "刚刚" }
        if seconds < 3600 { return "\(seconds / 60) 分钟前" }
        if seconds < 86_400 { return "\(seconds / 3600) 小时前" }
        return "\(seconds / 86_400) 天前"
    }

    // MARK: Definitions

    static var toolDefinitions: [BotJSONValue] {
        let bot: BotJSONValue = .object([
            "type": .string("string"),
            "description": .string("Bot 的名字，例如「研发」。只有一个 Bot 时可以省略。"),
        ])
        func tool(_ tool: Tool, _ description: String,
                  _ properties: [String: BotJSONValue], _ required: [String]) -> BotJSONValue {
            .object([
                "name": .string(tool.rawValue),
                "description": .string(description),
                "inputSchema": .object([
                    "type": .string("object"),
                    "properties": .object(properties),
                    "required": .array(required.map { .string($0) }),
                ]),
            ])
        }
        return [
            tool(.listBots,
                 "查看手机上 DSH Bot 团队有哪些 Bot，以及每个 Bot 现在是空闲、忙碌，还是在等用户确认。",
                 [:], []),
            tool(.assignTask,
                 "把一项工作（写代码、改功能、查资料等复杂任务）派给指定的 Bot：把用户的要求作为用户本人的消息发给它，和用户在手机上打字一样。立即返回「已派发」，不等它做完；之后用 check_progress 查看进度。闲聊不要用这个工具。",
                 [
                    "bot": bot,
                    "task": .object([
                        "type": .string("string"),
                        "description": .string("发给 Bot 的话，尽量用用户的原话，把要求说完整。"),
                    ]),
                 ], ["bot", "task"]),
            tool(.checkProgress,
                 "查看某个 Bot 的最新进展：是否还在忙、最近的回复、是否卡在等用户确认。用户问进度时调用，然后用一两句话转述。",
                 ["bot": bot], []),
            tool(.listFiles,
                 "只读：列出某个 Bot 工作区里的文件和文件夹。",
                 [
                    "bot": bot,
                    "path": .object([
                        "type": .string("string"),
                        "description": .string("工作区里的相对路径，省略表示根目录。"),
                    ]),
                 ], []),
            tool(.readFile,
                 "只读：查看某个 Bot 工作区里的文件或日志片段，用来核对 Bot 改得对不对。不能修改或删除文件。",
                 [
                    "bot": bot,
                    "path": .object([
                        "type": .string("string"),
                        "description": .string("工作区里的相对路径。"),
                    ]),
                    "start_line": .object([
                        "type": .string("integer"),
                        "description": .string("从第几行开始，默认 1。"),
                    ]),
                    "max_lines": .object([
                        "type": .string("integer"),
                        "description": .string("最多读多少行，默认 80，最多 200。"),
                    ]),
                    "tail_lines": .object([
                        "type": .string("integer"),
                        "description": .string("只看最后几行（适合日志），最多 200。"),
                    ]),
                 ], ["path"]),
            tool(.answerApproval,
                 "替用户回答某个 Bot 正在等待的确认（check_progress 会列出等待确认的事项）。先把要确认的内容念给用户听，用户同意后再调用。",
                 [
                    "bot": bot,
                    "decision": .object([
                        "type": .string("string"),
                        "enum": .array(XiaozhiApprovalDecision.allCases.map { .string($0.rawValue) }),
                        "description": .string("allow 允许这一次；always 允许并记住；deny 拒绝。默认 allow。"),
                    ]),
                    "index": .object([
                        "type": .string("integer"),
                        "description": .string("第几项等待确认的事项，从 1 开始，默认 1（最早的一项）。"),
                    ]),
                 ], []),
            tool(.scanDevices,
                 "扫描手机附近和已连接的设备（蓝牙、局域网、电视），告诉用户有哪些。",
                 [
                    "kind": .object([
                        "type": .string("string"),
                        "enum": .array(["all", "tv", "ble", "lan"].map { .string($0) }),
                        "description": .string("只扫某一类：tv 电视、ble 蓝牙、lan 局域网；默认 all。"),
                    ]),
                    "query": .object([
                        "type": .string("string"),
                        "description": .string("可选，设备名称里的关键词。"),
                    ]),
                 ], []),
        ]
    }

    // MARK: JSON-RPC

    static func result(id: BotJSONValue, _ result: BotJSONValue) -> BotJSONValue {
        .object(["jsonrpc": .string("2.0"), "id": id, "result": result])
    }

    static func error(id: BotJSONValue, code: Int, message: String) -> BotJSONValue {
        .object([
            "jsonrpc": .string("2.0"), "id": id,
            "error": .object(["code": .number(Double(code)), "message": .string(message)]),
        ])
    }

    static func encode(_ value: BotJSONValue) -> String {
        guard let data = try? value.encoded(), let text = String(data: data, encoding: .utf8) else {
            return #"{"jsonrpc":"2.0","id":null,"error":{"code":-32603,"message":"Internal error"}}"#
        }
        return text
    }
}
