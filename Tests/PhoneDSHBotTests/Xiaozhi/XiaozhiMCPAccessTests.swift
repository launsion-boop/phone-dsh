// SPDX-License-Identifier: MIT

import Foundation
import XCTest
@testable import PhoneDSHBot

private actor FakeTeam: XiaozhiTeamPort {
    var roster: [XiaozhiBotSummary]
    var assigned: [(botID: String, task: String)] = []
    var answered: [(botID: String, index: Int, decision: XiaozhiApprovalDecision)] = []
    var scans: [(categories: [String], query: String?)] = []
    var assignState: XiaozhiAssignment.State = .running
    var root: URL

    init(roster: [XiaozhiBotSummary], root: URL) {
        self.roster = roster
        self.root = root
    }

    func setAssignState(_ state: XiaozhiAssignment.State) { assignState = state }

    func bots() async throws -> [XiaozhiBotSummary] { roster }

    func assign(botID: String, task: String) async throws -> XiaozhiAssignment {
        assigned.append((botID, task))
        return XiaozhiAssignment(requestID: "agent:xiaozhi-1", botID: botID, task: task,
                                 startedAt: Date(timeIntervalSince1970: 1000), state: assignState)
    }

    func progress(botID: String) async throws -> XiaozhiBotProgress {
        let bot = roster.first { $0.id == botID }!
        return XiaozhiBotProgress(
            bot: bot,
            assignment: XiaozhiAssignment(requestID: "agent:xiaozhi-1", botID: botID, task: "改登录页",
                                          startedAt: Date(timeIntervalSince1970: 1000), state: .running),
            approvals: ["写入 src/login.swift"],
            lastReply: "我先读一下现有代码。",
            lastReplyAt: Date(timeIntervalSince1970: 1100))
    }

    func answerApproval(botID: String, index: Int, decision: XiaozhiApprovalDecision) async throws -> String {
        answered.append((botID, index, decision))
        return "写入 src/login.swift"
    }

    func scanDevices(categories: [String], query: String?) async throws -> XiaozhiDeviceScan {
        scans.append((categories, query))
        return XiaozhiDeviceScan(
            connected: [.init(name: "客厅电视", category: "tv", online: true)],
            nearby: [.init(name: "小智Link", category: "ble", online: true)])
    }

    func workspace(botID: String) async throws -> XiaozhiWorkspaceReader {
        XiaozhiWorkspaceReader(root: root.appendingPathComponent(botID),
                               vfsRoot: "/dsh/workspace/.dshbot/agents/\(botID)")
    }
}

private func object(_ text: String?) throws -> [String: BotJSONValue] {
    let data = try XCTUnwrap(text?.data(using: .utf8))
    return try XCTUnwrap(BotJSONValue.parse(data).objectValue)
}

private func toolText(_ reply: String?) throws -> (text: String, isError: Bool) {
    let result = try XCTUnwrap(object(reply)["result"]?.objectValue)
    let text = try XCTUnwrap(result["content"]?.arrayValue?.first?.objectValue?["text"]?.stringValue)
    return (text, result["isError"]?.boolValue ?? false)
}

private func call(_ name: String, _ arguments: String = "{}", id: Int = 7) -> String {
    #"{"jsonrpc":"2.0","id":\#(id),"method":"tools/call","params":{"name":"\#(name)","arguments":\#(arguments)}}"#
}

final class XiaozhiMCPAccessTests: XCTestCase {
    private var root: URL!
    private var team: FakeTeam!
    private var server: XiaozhiMCPServer!

    override func setUp() async throws {
        root = FileManager.default.temporaryDirectory
            .appendingPathComponent("xiaozhi-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        team = FakeTeam(roster: [
            XiaozhiBotSummary(id: "main", name: "小助手", isMain: true),
            XiaozhiBotSummary(id: "agent-rd", name: "研发", busy: true, pendingApprovals: 1),
            XiaozhiBotSummary(id: "agent-wr", name: "写作 Bot"),
        ], root: root)
        server = XiaozhiMCPServer(port: team, now: { Date(timeIntervalSince1970: 1300) })
    }

    override func tearDown() async throws {
        try? FileManager.default.removeItem(at: root)
    }

    // MARK: Endpoint

    func testEndpointAcceptsConsoleAddressAndHidesToken() throws {
        let endpoint = try XiaozhiMCPEndpoint.parse(
            "  复制的地址：wss://api.xiaozhi.me/mcp/?token=abc.def.ghij1234\n")
        XCTAssertEqual(endpoint.url.absoluteString, "wss://api.xiaozhi.me/mcp/?token=abc.def.ghij1234")
        XCTAssertEqual(endpoint.displayText, "wss://api.xiaozhi.me/mcp/?token=••••1234")
        XCTAssertFalse(endpoint.displayText.contains("abc.def"))
    }

    func testEndpointRejectsBadInput() {
        XCTAssertThrowsError(try XiaozhiMCPEndpoint.parse(" ")) {
            XCTAssertEqual($0 as? XiaozhiMCPEndpointError, .empty)
        }
        XCTAssertThrowsError(try XiaozhiMCPEndpoint.parse("ws://api.xiaozhi.me/mcp/?token=a")) {
            XCTAssertEqual($0 as? XiaozhiMCPEndpointError, .insecureScheme)
        }
        XCTAssertThrowsError(try XiaozhiMCPEndpoint.parse("wss://api.xiaozhi.me/mcp/")) {
            XCTAssertEqual($0 as? XiaozhiMCPEndpointError, .missingToken)
        }
        XCTAssertThrowsError(try XiaozhiMCPEndpoint.parse("hello")) {
            XCTAssertEqual($0 as? XiaozhiMCPEndpointError, .notAddress)
        }
    }

    func testEndpointReadsJWTExpiry() throws {
        let payload = Data(#"{"exp":1798761600}"#.utf8).base64EncodedString()
            .replacingOccurrences(of: "=", with: "")
        let endpoint = try XiaozhiMCPEndpoint.parse("wss://api.xiaozhi.me/mcp/?token=eyJhbGciOiJIUzI1NiJ9.\(payload).sig")
        XCTAssertEqual(endpoint.expiresAt, Date(timeIntervalSince1970: 1_798_761_600))
    }

    // MARK: JSON-RPC

    func testInitializePingAndNotifications() async throws {
        let initialize = try object(await server.handle(
            #"{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2024-11-05","capabilities":{}}}"#))
        let result = try XCTUnwrap(initialize["result"]?.objectValue)
        XCTAssertEqual(result["protocolVersion"]?.stringValue, "2024-11-05")
        XCTAssertNotNil(result["capabilities"]?.objectValue?["tools"])
        XCTAssertEqual(result["serverInfo"]?.objectValue?["name"]?.stringValue, "DSH Bot")

        let ping = try object(await server.handle(#"{"jsonrpc":"2.0","id":"p","method":"ping"}"#))
        XCTAssertEqual(ping["id"]?.stringValue, "p")
        XCTAssertEqual(ping["result"], .object([:]))

        let none = await server.handle(#"{"jsonrpc":"2.0","method":"notifications/initialized"}"#)
        XCTAssertNil(none)
        let unknown = try object(await server.handle(#"{"jsonrpc":"2.0","id":2,"method":"resources/list"}"#))
        XCTAssertEqual(unknown["error"]?.objectValue?["code"]?.intValue, -32601)
        let garbage = try object(await server.handle("not json"))
        XCTAssertEqual(garbage["error"]?.objectValue?["code"]?.intValue, -32700)
    }

    func testToolsListHasTheSevenTools() async throws {
        let list = try object(await server.handle(#"{"jsonrpc":"2.0","id":3,"method":"tools/list"}"#))
        let tools = try XCTUnwrap(list["result"]?.objectValue?["tools"]?.arrayValue)
        let names = tools.compactMap { $0.objectValue?["name"]?.stringValue }
        XCTAssertEqual(names, ["list_bots", "assign_task", "check_progress", "list_files", "read_file",
                               "answer_approval", "scan_devices"])
        for tool in tools {
            XCTAssertEqual(tool.objectValue?["inputSchema"]?.objectValue?["type"]?.stringValue, "object")
        }
    }

    // MARK: Tools

    func testListBotsShowsState() async throws {
        let (text, isError) = try toolText(await server.handle(call("list_bots")))
        XCTAssertFalse(isError)
        XCTAssertTrue(text.contains("手机上有 3 个 Bot"))
        XCTAssertTrue(text.contains("小助手（主 Bot）：空闲"))
        XCTAssertTrue(text.contains("研发：忙碌，等待确认 1 项"))
    }

    func testAssignResolvesSpokenNameAndReturnsAtOnce() async throws {
        let (text, isError) = try toolText(await server.handle(
            call("assign_task", #"{"bot":"研发 Bot","task":"  把登录页改成手机号登录 "}"#)))
        XCTAssertFalse(isError)
        XCTAssertTrue(text.hasPrefix("已派发给「研发」"))
        let assigned = await team.assigned
        XCTAssertEqual(assigned.count, 1)
        XCTAssertEqual(assigned.first?.botID, "agent-rd")
        XCTAssertEqual(assigned.first?.task, "把登录页改成手机号登录")
    }

    func testAssignQueuedAndRefusals() async throws {
        await team.setAssignState(.queued)
        let queued = try toolText(await server.handle(call("assign_task", #"{"bot":"写作","task":"写周报"}"#)))
        XCTAssertTrue(queued.text.contains("排在当前工作之后"))

        let empty = try toolText(await server.handle(call("assign_task", #"{"bot":"写作","task":" "}"#)))
        XCTAssertTrue(empty.isError)
        let missing = try toolText(await server.handle(call("assign_task", #"{"bot":"财务","task":"记账"}"#)))
        XCTAssertTrue(missing.isError)
        XCTAssertTrue(missing.text.contains("可选：小助手、研发、写作 Bot"))
        let unnamed = try toolText(await server.handle(call("assign_task", #"{"task":"记账"}"#)))
        XCTAssertTrue(unnamed.isError)
        let assigned = await team.assigned
        XCTAssertEqual(assigned.map(\.botID), ["agent-wr"])
    }

    func testCheckProgressReportsApprovalsAndReply() async throws {
        let (text, isError) = try toolText(await server.handle(call("check_progress", #"{"bot":"研发"}"#)))
        XCTAssertFalse(isError)
        XCTAssertTrue(text.contains("「研发」现在忙碌，等待确认 1 项。"))
        XCTAssertTrue(text.contains("小智最近派的任务（5 分钟前）：改登录页。状态：进行中。"))
        XCTAssertTrue(text.contains("在等用户在手机上确认 1 项"))
        XCTAssertTrue(text.contains("最新回复（3 分钟前）：我先读一下现有代码。"))
    }

    func testListAndReadFilesStayReadOnlyInsideWorkspace() async throws {
        let workspace = root.appendingPathComponent("agent-rd/src", isDirectory: true)
        try FileManager.default.createDirectory(at: workspace, withIntermediateDirectories: true)
        try "line1\nline2\nline3\n".write(to: workspace.appendingPathComponent("a.txt"), atomically: true, encoding: .utf8)
        try "x".write(to: workspace.appendingPathComponent(".secret"), atomically: true, encoding: .utf8)
        try "outside".write(to: root.appendingPathComponent("outside.txt"), atomically: true, encoding: .utf8)
        try FileManager.default.createSymbolicLink(
            at: workspace.appendingPathComponent("link.txt"),
            withDestinationURL: root.appendingPathComponent("outside.txt"))

        let listing = try toolText(await server.handle(call("list_files", #"{"bot":"研发","path":"src"}"#)))
        XCTAssertFalse(listing.isError)
        XCTAssertTrue(listing.text.contains("- a.txt（18 字节）"))
        XCTAssertTrue(listing.text.contains("另有 1 个隐藏项"))

        let read = try toolText(await server.handle(
            call("read_file", #"{"bot":"研发","path":"/dsh/workspace/.dshbot/agents/agent-rd/src/a.txt","start_line":2}"#)))
        XCTAssertFalse(read.isError)
        XCTAssertEqual(read.text, "src/a.txt 第 2–3 行（共 3 行）：\nline2\nline3")

        let tail = try toolText(await server.handle(call("read_file", #"{"bot":"研发","path":"src/a.txt","tail_lines":1}"#)))
        XCTAssertTrue(tail.text.hasSuffix("\nline3"))

        for escape in ["../outside.txt", "src/../../outside.txt", "src/link.txt"] {
            let refused = try toolText(await server.handle(
                call("read_file", #"{"bot":"研发","path":"\#(escape)"}"#)))
            XCTAssertTrue(refused.isError, escape)
            XCTAssertFalse(refused.text.contains("outside"), escape)
        }
        let empty = try toolText(await server.handle(call("list_files", #"{"bot":"写作"}"#)))
        XCTAssertEqual(empty.text, "「写作 Bot」的工作区是空的。")
    }

    func testReaderCapsLinesAndRefusesBinary() throws {
        let dir = root.appendingPathComponent("r", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let long = (1...500).map { "line \($0)" }.joined(separator: "\n")
        try long.write(to: dir.appendingPathComponent("log.txt"), atomically: true, encoding: .utf8)
        try Data([0x50, 0x00, 0x01]).write(to: dir.appendingPathComponent("bin"))
        let reader = XiaozhiWorkspaceReader(root: dir)

        let page = try reader.read("log.txt", maxLines: 1000)
        XCTAssertEqual(page.firstLine, 1)
        XCTAssertEqual(page.lastLine, XiaozhiWorkspaceReader.maxLines)
        XCTAssertEqual(page.totalLines, 500)
        let end = try reader.read("log.txt", tailLines: 2)
        XCTAssertEqual(end.text, "line 499\nline 500")
        XCTAssertThrowsError(try reader.read("bin"))
        XCTAssertThrowsError(try reader.read("missing.txt"))
    }

    func testAnswerApprovalAndRefusals() async throws {
        let allowed = try toolText(await server.handle(call("answer_approval", #"{"bot":"研发"}"#)))
        XCTAssertFalse(allowed.isError)
        XCTAssertEqual(allowed.text, "已允许「研发」：写入 src/login.swift。")
        let denied = try toolText(await server.handle(
            call("answer_approval", #"{"bot":"研发","decision":"拒绝","index":1}"#)))
        XCTAssertTrue(denied.text.hasPrefix("已拒绝"))
        let outOfRange = try toolText(await server.handle(
            call("answer_approval", #"{"bot":"研发","index":2}"#)))
        XCTAssertTrue(outOfRange.isError)
        let nothing = try toolText(await server.handle(call("answer_approval", #"{"bot":"写作"}"#)))
        XCTAssertEqual(nothing.text, "「写作 Bot」现在没有等待确认的操作。")
        let bad = try toolText(await server.handle(
            call("answer_approval", #"{"bot":"研发","decision":"maybe"}"#)))
        XCTAssertTrue(bad.isError)
        let answered = await team.answered
        XCTAssertEqual(answered.map(\.decision), [.allow, .deny])
        XCTAssertEqual(answered.map(\.botID), ["agent-rd", "agent-rd"])
    }

    func testScanDevices() async throws {
        let scan = try toolText(await server.handle(call("scan_devices", #"{"kind":"tv","query":" 客厅 "}"#)))
        XCTAssertFalse(scan.isError)
        XCTAssertTrue(scan.text.contains("已连接 1 台：\n- 客厅电视（电视）"))
        XCTAssertTrue(scan.text.contains("附近发现 1 台可连接：\n- 小智Link（蓝牙）"))
        let scans = await team.scans
        XCTAssertEqual(scans.first?.categories, ["tv"])
        XCTAssertEqual(scans.first?.query, "客厅")
        let bad = try toolText(await server.handle(call("scan_devices", #"{"kind":"usb"}"#)))
        XCTAssertTrue(bad.isError)
    }

    func testNormalizeVoiceNames() {
        XCTAssertEqual(XiaozhiMCPServer.normalize("研发 Bot"), "研发")
        XCTAssertEqual(XiaozhiMCPServer.normalize("「研发」机器人"), "研发")
        XCTAssertEqual(XiaozhiMCPServer.normalize("Bot"), "bot")
    }
}

// MARK: - Connection

private final class ScriptedSocket: XiaozhiWebSocket, @unchecked Sendable {
    private let lock = NSLock()
    private var inbox: [String]
    private var continuation: CheckedContinuation<String, Error>?
    private(set) var sent: [String] = []
    let failOpen: XiaozhiWebSocketError?
    private(set) var closed = false

    init(frames: [String], failOpen: XiaozhiWebSocketError? = nil) {
        inbox = frames
        self.failOpen = failOpen
    }

    func open() async throws { if let failOpen { throw failOpen } }

    func receive() async throws -> String {
        try await withCheckedThrowingContinuation { continuation in
            lock.lock()
            if closed {
                lock.unlock()
                continuation.resume(throwing: XiaozhiWebSocketError.closed)
            } else if !inbox.isEmpty {
                let next = inbox.removeFirst()
                lock.unlock()
                continuation.resume(returning: next)
            } else {
                self.continuation = continuation
                lock.unlock()
            }
        }
    }

    func send(_ text: String) async throws {
        lock.lock(); sent.append(text); lock.unlock()
    }

    func ping() async throws {}

    func close() {
        lock.lock()
        closed = true
        let pending = continuation
        continuation = nil
        lock.unlock()
        pending?.resume(throwing: XiaozhiWebSocketError.closed)
    }

    var sentCount: Int { lock.lock(); defer { lock.unlock() }; return sent.count }
}

private final class StatusLog: @unchecked Sendable {
    private let lock = NSLock()
    private var values: [XiaozhiConnectionStatus] = []
    func append(_ value: XiaozhiConnectionStatus) { lock.lock(); values.append(value); lock.unlock() }
    var all: [XiaozhiConnectionStatus] { lock.lock(); defer { lock.unlock() }; return values }
}

final class XiaozhiMCPConnectionTests: XCTestCase {
    private func waitUntil(_ condition: @escaping () -> Bool, file: StaticString = #filePath,
                           line: UInt = #line) async {
        for _ in 0..<400 where !condition() {
            try? await Task.sleep(nanoseconds: 5_000_000)
        }
        XCTAssertTrue(condition(), file: file, line: line)
    }

    func testAnswersRequestsThenRetriesAfterRejection() async throws {
        let team = FakeTeam(roster: [XiaozhiBotSummary(id: "main", name: "小助手", isMain: true)],
                            root: FileManager.default.temporaryDirectory)
        let endpoint = try XiaozhiMCPEndpoint.parse("wss://api.xiaozhi.me/mcp/?token=t")
        let rejected = ScriptedSocket(frames: [], failOpen: .rejected(status: 401))
        let live = ScriptedSocket(frames: [
            #"{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}"#,
            #"{"jsonrpc":"2.0","method":"notifications/initialized"}"#,
            #"{"jsonrpc":"2.0","id":2,"method":"tools/list"}"#,
        ])
        let sockets = SocketQueue([rejected, live])
        let statuses = StatusLog()
        let sleeps = StatusLogDelays()
        let connection = XiaozhiMCPConnection(
            endpoint: endpoint, server: XiaozhiMCPServer(port: team),
            makeSocket: { _ in sockets.next() },
            onStatus: { statuses.append($0) },
            sleep: { delay in
                sleeps.append(delay)
                if delay == XiaozhiMCPConnection.pingInterval {
                    try await Task.sleep(nanoseconds: 60_000_000_000)
                }
            })
        await connection.start()
        await waitUntil { live.sentCount == 2 }
        XCTAssertEqual(sleeps.all.first, XiaozhiMCPConnection.rejectedBackoff)
        XCTAssertTrue(statuses.all.contains {
            if case .waiting(_, .rejected(status: 401)) = $0 { return true }
            return false
        })
        XCTAssertTrue(statuses.all.contains {
            if case .online = $0 { return true }
            return false
        })
        XCTAssertTrue(live.sent[0].contains(#""protocolVersion":"2024-11-05""#))
        XCTAssertTrue(live.sent[1].contains("assign_task"))

        await connection.stop()
        XCTAssertTrue(live.closed)
        XCTAssertEqual(statuses.all.last, .off)
    }
}

private final class SocketQueue: @unchecked Sendable {
    private let lock = NSLock()
    private var sockets: [ScriptedSocket]
    init(_ sockets: [ScriptedSocket]) { self.sockets = sockets }
    func next() -> any XiaozhiWebSocket {
        lock.lock(); defer { lock.unlock() }
        return sockets.count > 1 ? sockets.removeFirst() : sockets[0]
    }
}

private final class StatusLogDelays: @unchecked Sendable {
    private let lock = NSLock()
    private var values: [TimeInterval] = []
    func append(_ value: TimeInterval) { lock.lock(); values.append(value); lock.unlock() }
    var all: [TimeInterval] { lock.lock(); defer { lock.unlock() }; return values }
}
