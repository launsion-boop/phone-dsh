// SPDX-License-Identifier: MIT
// Native `/mcp/native` SSE keepalive streaming and protocol boundary tests (GAP-36).

import Foundation
import XCTest
@testable import PhoneDSHLoopback

final class NativeMCPSSETests: XCTestCase {

    // MARK: - Golden decision table & RFC 9110 Accept parsing

    func testGoldenLongCallDecisionsMatchSpec() throws {
        let root = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent()
            .deletingLastPathComponent()
            .deletingLastPathComponent()
        let goldenURL = root.appendingPathComponent("spec/v1/golden/mcp-long-call/cases.json")
        let data = try Data(contentsOf: goldenURL)
        let json = try XCTUnwrap(try JSONSerialization.jsonObject(with: data) as? [String: Any])
        let constants = try XCTUnwrap(json["constants"] as? [String: Any])
        XCTAssertEqual(constants["keepalive_bytes"] as? String,
                       String(decoding: NativeMCPStreaming.keepaliveBytes, as: UTF8.self))
        XCTAssertEqual(NativeMCPLongCallTiming.standard.streamAfter, .seconds(5))
        XCTAssertEqual(NativeMCPLongCallTiming.standard.keepaliveInterval, .seconds(15))

        let decisions = try XCTUnwrap(json["decisions"] as? [[String: Any]])
        XCTAssertFalse(decisions.isEmpty)
        for entry in decisions {
            let name = try XCTUnwrap(entry["name"] as? String)
            let method = entry["method"] as? String
            let batch = try XCTUnwrap(entry["batch"] as? Bool)
            let accept = entry["accept"] as? String
            let slow = try XCTUnwrap(entry["slow"] as? Bool)
            let expect = try XCTUnwrap(entry["expect"] as? String)

            let qualifies = NativeMCPStreaming.streamsLongCall(
                method: method,
                batch: batch,
                hasID: true,
                accept: accept
            )
            if slow {
                XCTAssertEqual(qualifies, expect == "stream", "golden case failed: \(name)")
            } else {
                XCTAssertEqual(expect, "json", "fast case should stay json: \(name)")
            }
        }

        // Additional RFC 9110 & JSON-RPC edge cases.
        XCTAssertFalse(NativeMCPStreaming.acceptsEventStream(nil))
        XCTAssertFalse(NativeMCPStreaming.acceptsEventStream(""))
        XCTAssertFalse(NativeMCPStreaming.acceptsEventStream("*/*"))
        XCTAssertFalse(NativeMCPStreaming.acceptsEventStream("text/*"))
        XCTAssertFalse(NativeMCPStreaming.acceptsEventStream("text/event-stream;q=0"))
        XCTAssertFalse(NativeMCPStreaming.acceptsEventStream("text/event-stream; q=0.000"))
        XCTAssertTrue(NativeMCPStreaming.acceptsEventStream("TEXT/EVENT-STREAM; q=0.8"))
        XCTAssertTrue(NativeMCPStreaming.acceptsEventStream("application/json, text/event-stream;level=1;q=0.5"))

        // Notification (missing `id`) must not stream; `"id": null` is a request per mcp-endpoint.md §7.
        let notification = Data(#"{"jsonrpc":"2.0","method":"tools/call","params":{"name":"a"}}"#.utf8)
        let nullIDRequest = Data(#"{"jsonrpc":"2.0","id":null,"method":"tools/call","params":{"name":"a"}}"#.utf8)
        let batchRequest = Data(#"[{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"a"}}]"#.utf8)
        XCTAssertFalse(NativeMCPStreaming.shouldStreamLongCall(
            httpMethod: "POST", body: notification, accept: "text/event-stream"))
        XCTAssertTrue(NativeMCPStreaming.shouldStreamLongCall(
            httpMethod: "POST", body: nullIDRequest, accept: "text/event-stream"))
        XCTAssertFalse(NativeMCPStreaming.shouldStreamLongCall(
            httpMethod: "POST", body: batchRequest, accept: "text/event-stream"))
        XCTAssertFalse(NativeMCPStreaming.shouldStreamLongCall(
            httpMethod: "GET", body: nullIDRequest, accept: "text/event-stream"))

        // Multiline pretty-printed JSON is compacted into one single `data:` line.
        let pretty = Data("{\n  \"jsonrpc\": \"2.0\",\n  \"id\": 1,\n  \"result\": {\"ok\": true}\n}".utf8)
        let frame = String(decoding: NativeMCPStreaming.eventFrame(for: pretty), as: UTF8.self)
        XCTAssertTrue(frame.hasPrefix("event: message\ndata: "))
        XCTAssertTrue(frame.hasSuffix("\n\n"))
        let payload = String(frame.dropFirst("event: message\ndata: ".count).dropLast(2))
        XCTAssertFalse(payload.contains("\n"))
        XCTAssertFalse(payload.contains("\r"))
    }

    // MARK: - Non-SSE sync JSON compatibility

    func testNonSSERequestsKeepUnchangedJSONSyncBehavior() async throws {
        let replyBody = Data(#"{"jsonrpc":"2.0","id":1,"result":{"ok":true}}"#.utf8)
        let mcp = ControllableNativeMCP(delay: .milliseconds(40), response: NativeMCPResponse(status: 200, body: replyBody))
        let server = LoopbackServer(
            routes: LoopbackRoutes(nativeMCP: mcp),
            nativeMCPLongCallTiming: NativeMCPLongCallTiming(
                streamAfter: .milliseconds(5),
                keepaliveInterval: .milliseconds(10)
            )
        )
        let endpoint = try await server.start()
        defer { Task { await server.stop() } }

        let client = TestHTTPClient(endpoint: endpoint)
        let toolCall = Data(#"{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"slow"}}"#.utf8)
        let toolsList = Data(#"{"jsonrpc":"2.0","id":2,"method":"tools/list"}"#.utf8)
        let batch = Data(#"[{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"slow"}}]"#.utf8)
        let notification = Data(#"{"jsonrpc":"2.0","method":"tools/call","params":{"name":"slow"}}"#.utf8)

        let syncCases: [(String, [String: String], Data)] = [
            ("no Accept", [:], toolCall),
            ("application/json", ["Accept": "application/json"], toolCall),
            ("wildcard */*", ["Accept": "*/*"], toolCall),
            ("q=0 rejected", ["Accept": "text/event-stream;q=0"], toolCall),
            ("tools/list", ["Accept": "application/json, text/event-stream"], toolsList),
            ("batch array", ["Accept": "application/json, text/event-stream"], batch),
            ("notification without id", ["Accept": "application/json, text/event-stream"], notification),
        ]

        for (label, headers, body) in syncCases {
            let (response, data) = try await client.send("POST", "/mcp/native", headers: headers, body: body)
            XCTAssertEqual(response.statusCode, 200, label)
            XCTAssertEqual(response.value(forHTTPHeaderField: "Content-Type"), "application/json", label)
            XCTAssertEqual(response.value(forHTTPHeaderField: "Content-Length"), "\(replyBody.count)", label)
            XCTAssertEqual(data, replyBody, label)
        }
    }

    func testClosedAdmissionReturns503JSONEvenWithSSEAccept() async throws {
        let mcp = ControllableNativeMCP(delay: .seconds(2), response: NativeMCPResponse(status: 200, body: Data("{}".utf8)))
        let server = LoopbackServer(
            routes: LoopbackRoutes(nativeMCP: mcp, admission: { .closed }),
            nativeMCPLongCallTiming: NativeMCPLongCallTiming(streamAfter: .zero, keepaliveInterval: .milliseconds(20))
        )
        let endpoint = try await server.start()
        defer { Task { await server.stop() } }

        let client = TestHTTPClient(endpoint: endpoint)
        let body = Data(#"{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"slow"}}"#.utf8)
        let (response, data) = try await client.send(
            "POST", "/mcp/native",
            headers: ["Accept": "application/json, text/event-stream"],
            body: body
        )
        XCTAssertEqual(response.statusCode, 503)
        XCTAssertTrue(response.value(forHTTPHeaderField: "Content-Type")?.contains("application/json") == true)
        XCTAssertFalse(String(decoding: data, as: UTF8.self).contains("event: message"))
        let handled = await mcp.callCount
        XCTAssertEqual(handled, 0)
    }

    func testFastToolCallWithSSEAcceptStaysSyncJSON() async throws {
        let replyBody = Data(#"{"jsonrpc":"2.0","id":1,"result":{"fast":true}}"#.utf8)
        let mcp = ControllableNativeMCP(delay: .zero, response: NativeMCPResponse(status: 200, body: replyBody))
        let server = LoopbackServer(
            routes: LoopbackRoutes(nativeMCP: mcp),
            nativeMCPLongCallTiming: NativeMCPLongCallTiming(
                streamAfter: .seconds(2),
                keepaliveInterval: .milliseconds(50)
            )
        )
        let endpoint = try await server.start()
        defer { Task { await server.stop() } }

        let client = TestHTTPClient(endpoint: endpoint)
        let body = Data(#"{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"fast"}}"#.utf8)
        let (response, data) = try await client.send(
            "POST", "/mcp/native",
            headers: ["Accept": "application/json, text/event-stream"],
            body: body
        )
        XCTAssertEqual(response.statusCode, 200)
        XCTAssertEqual(response.value(forHTTPHeaderField: "Content-Type"), "application/json")
        XCTAssertEqual(response.value(forHTTPHeaderField: "Content-Length"), "\(replyBody.count)")
        XCTAssertEqual(data, replyBody)
    }

    // MARK: - SSE keepalive stream & disconnect cancellation

    func testSlowToolCallWithSSEAcceptEmitsKeepalivesAndMessageEvent() async throws {
        let replyBody = Data(#"{"jsonrpc":"2.0","id":7,"result":{"done":true}}"#.utf8)
        let mcp = ControllableNativeMCP(delay: .milliseconds(160), response: NativeMCPResponse(status: 200, body: replyBody))
        let server = LoopbackServer(
            routes: LoopbackRoutes(nativeMCP: mcp),
            nativeMCPLongCallTiming: NativeMCPLongCallTiming(
                streamAfter: .milliseconds(25),
                keepaliveInterval: .milliseconds(35)
            )
        )
        let endpoint = try await server.start()
        defer { Task { await server.stop() } }

        let port = try XCTUnwrap(endpoint.baseURL.port).clampedToUInt16
        let raw = RawTCPClient(port: port)
        try await raw.connect()
        defer { raw.close() }

        let body = Data(#"{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"long_op"}}"#.utf8)
        let requestText =
            "POST /mcp/native HTTP/1.1\r\n" +
            "Host: 127.0.0.1:\(port)\r\n" +
            "Authorization: Bearer \(endpoint.token)\r\n" +
            "Accept: text/event-stream;q=0.9, application/json\r\n" +
            "Content-Type: application/json\r\n" +
            "Content-Length: \(body.count)\r\n\r\n"
        var wire = Data(requestText.utf8)
        wire.append(body)
        try await raw.send(wire)

        let headData = try await raw.readUntil(Data("\r\n\r\n".utf8), timeout: 3)
        let head = String(decoding: headData, as: UTF8.self)
        XCTAssertTrue(head.hasPrefix("HTTP/1.1 200 OK\r\n"), head)
        XCTAssertTrue(head.lowercased().contains("content-type: text/event-stream"), head)
        XCTAssertTrue(head.lowercased().contains("cache-control: no-store"), head)
        XCTAssertTrue(head.lowercased().contains("connection: close"), head)
        XCTAssertFalse(head.lowercased().contains("content-length:"), head)

        // Read until the terminating `event: message` frame arrives.
        let messageEnd = Data("\n\n".utf8)
        var keepaliveCount = 0
        var finalEvent: String?
        for _ in 0..<20 {
            let chunk = try await raw.readUntil(messageEnd, timeout: 3)
            let text = String(decoding: chunk, as: UTF8.self)
            if text == ": keepalive\n\n" {
                keepaliveCount += 1
            } else {
                finalEvent = text
                break
            }
        }
        XCTAssertGreaterThanOrEqual(keepaliveCount, 2, "expected periodic keepalive frames while tool ran")
        XCTAssertEqual(finalEvent, "event: message\ndata: \(String(decoding: replyBody, as: UTF8.self))\n\n")
    }

    func testClientDisconnectCancelsKeepaliveImmediatelyWithoutLeaking() async throws {
        let gate = AsyncGate()
        let mcp = GatedNativeMCP(gate: gate)
        // Use a very long keepalive interval after the first tick so any failure
        // to cancel the sleep task on disconnect would stall teardown.
        let server = LoopbackServer(
            routes: LoopbackRoutes(nativeMCP: mcp),
            nativeMCPLongCallTiming: NativeMCPLongCallTiming(
                streamAfter: .milliseconds(15),
                keepaliveInterval: .milliseconds(25)
            )
        )
        let endpoint = try await server.start()

        let port = try XCTUnwrap(endpoint.baseURL.port).clampedToUInt16
        let raw = RawTCPClient(port: port)
        try await raw.connect()

        let body = Data(#"{"jsonrpc":"2.0","id":9,"method":"tools/call","params":{"name":"gated"}}"#.utf8)
        let requestText =
            "POST /mcp/native HTTP/1.1\r\n" +
            "Host: 127.0.0.1:\(port)\r\n" +
            "Authorization: Bearer \(endpoint.token)\r\n" +
            "Accept: application/json, text/event-stream\r\n" +
            "Content-Type: application/json\r\n" +
            "Content-Length: \(body.count)\r\n\r\n"
        var wire = Data(requestText.utf8)
        wire.append(body)
        try await raw.send(wire)

        let headData = try await raw.readUntil(Data("\r\n\r\n".utf8), timeout: 3)
        XCTAssertTrue(String(decoding: headData, as: UTF8.self).lowercased().contains("text/event-stream"))
        let firstKeepalive = try await raw.readUntil(Data("\n\n".utf8), timeout: 3)
        XCTAssertEqual(String(decoding: firstKeepalive, as: UTF8.self), ": keepalive\n\n")

        // Abruptly disconnect client mid-stream while tool is still gated.
        raw.close()

        // Verify the server remains healthy and answers a subsequent non-SSE request immediately.
        let client = TestHTTPClient(endpoint: endpoint)
        let pingBody = Data(#"{"jsonrpc":"2.0","id":10,"method":"ping"}"#.utf8)
        let (pingResponse, _) = try await client.send("POST", "/mcp/native", body: pingBody)
        XCTAssertEqual(pingResponse.statusCode, 200)

        // Release tool gate and stop server promptly; no leaked SSE heartbeat task should hang stop().
        await gate.open()
        let startStop = ContinuousClock.now
        await server.stop()
        let elapsed = ContinuousClock.now - startStop
        XCTAssertLessThan(elapsed, .seconds(2))
    }
}

// MARK: - Fakes

private actor ControllableNativeMCP: NativeMCPServing {
    private let delay: Duration
    private let response: NativeMCPResponse
    private(set) var callCount = 0

    init(delay: Duration, response: NativeMCPResponse) {
        self.delay = delay
        self.response = response
    }

    func handle(_ request: LoopbackRequest) async -> NativeMCPResponse {
        callCount += 1
        if delay > .zero {
            try? await Task.sleep(for: delay)
        }
        return response
    }
}

private actor AsyncGate {
    private var isOpen = false
    private var waiters: [CheckedContinuation<Void, Never>] = []

    func wait() async {
        if isOpen { return }
        await withCheckedContinuation { continuation in
            if isOpen {
                continuation.resume()
            } else {
                waiters.append(continuation)
            }
        }
    }

    func open() {
        isOpen = true
        let pending = waiters
        waiters.removeAll()
        pending.forEach { $0.resume() }
    }
}

private actor GatedNativeMCP: NativeMCPServing {
    private let gate: AsyncGate

    init(gate: AsyncGate) {
        self.gate = gate
    }

    func handle(_ request: LoopbackRequest) async -> NativeMCPResponse {
        if let dict = try? JSONSerialization.jsonObject(with: request.body) as? [String: Any],
           (dict["method"] as? String) == "ping" {
            return NativeMCPResponse(status: 200, body: Data(#"{"jsonrpc":"2.0","id":10,"result":{}}"#.utf8))
        }
        await gate.wait()
        return NativeMCPResponse(status: 200, body: Data(#"{"jsonrpc":"2.0","id":9,"result":{"ok":true}}"#.utf8))
    }

    func cancelPendingOperations() async {
        await gate.open()
    }
}

private extension Int {
    var clampedToUInt16: UInt16 { UInt16(clamping: self) }
}
