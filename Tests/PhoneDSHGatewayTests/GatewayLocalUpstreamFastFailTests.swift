// SPDX-License-Identifier: MIT
// P05: a closed loopback upstream is a dead endpoint, not "the radio is down".
// The gateway must not wait for connectivity against the App's own listener and
// must fail a refused connection well inside the Worker's boot/resume budget.
// External upstreams keep the existing wait-for-connectivity policy.

import Foundation
import XCTest
import PhoneDSHAgentCore
@testable import PhoneDSHGateway

private final class GatewayFastFailLineBox: @unchecked Sendable {
    private let lock = NSLock()
    private var storage: [String] = []

    func append(_ line: String) {
        lock.lock()
        storage.append(line)
        lock.unlock()
    }

    var lines: [String] {
        lock.lock()
        defer { lock.unlock() }
        return storage
    }
}

final class GatewayLocalUpstreamFastFailTests: XCTestCase {
    func testLoopbackSessionDoesNotWaitAndUsesShortRequestTimeout() throws {
        let coordinator = GatewaySessionCoordinator(
            allowedHosts: [GatewayHostRule(rawValue: "127.0.0.1")!])
        defer { coordinator.invalidate() }
        _ = coordinator.makeSession(timeout: 60)

        let external = try XCTUnwrap(coordinator.session())
        XCTAssertTrue(external.configuration.waitsForConnectivity)
        XCTAssertEqual(external.configuration.timeoutIntervalForRequest, 60)
        XCTAssertEqual(external.configuration.timeoutIntervalForResource, 600)

        let local = try XCTUnwrap(coordinator.localSession())
        XCTAssertFalse(local.configuration.waitsForConnectivity)
        XCTAssertEqual(local.configuration.timeoutIntervalForRequest, 30)
        // A streaming loopback body may still run long; only the idle bound is
        // shortened.
        XCTAssertEqual(local.configuration.timeoutIntervalForResource, 600)
    }

    func testRefusedLoopbackUpstreamFailsInsideTwoSecondsWithoutWaiting() async throws {
        let lines = GatewayFastFailLineBox()
        let diagnostics = GatewayUpstreamDiagnostics(
            sink: { lines.append($0) },
            slowRequestMilliseconds: 2_000)
        let coordinator = GatewaySessionCoordinator(
            allowedHosts: [GatewayHostRule(rawValue: "127.0.0.1")!],
            diagnostics: diagnostics)
        defer { coordinator.invalidate() }
        _ = coordinator.makeSession(timeout: 60)

        // Port 1 is not a bound loopback service. With the old session this
        // request spent the resource timeout waiting for connectivity.
        var request = URLRequest(url: URL(string: "http://127.0.0.1:1/v1/http")!)
        request.httpMethod = "POST"
        request.httpBody = Data(#"{"method":"tools/list"}"#.utf8)
        let started = ProcessInfo.processInfo.systemUptime
        let error = try await failure(of: coordinator.begin(request))
        let elapsed = ProcessInfo.processInfo.systemUptime - started

        XCTAssertLessThan(elapsed, 2, "a refused loopback connection must fail fast")
        XCTAssertTrue(error is URLError)
        let text = lines.lines.joined(separator: "\n")
        XCTAssertFalse(text.contains("waiting-for-connectivity"),
                       "the local pool must never enter waiting-for-connectivity: \(text)")
        XCTAssertTrue(text.contains("host=127.0.0.1"), "unexpected: \(text)")
        XCTAssertTrue(text.contains("error=URLError:"), "unexpected: \(text)")
    }

    func testModelGatewayBuildsTheLocalPoolFromTheSameConfiguration() async throws {
        let configuration = ModelGatewayConfiguration(
            allowedUpstreamHosts: ["127.0.0.1"],
            upstreamRequestTimeout: 60)
        let gateway = ModelGateway(configuration: configuration,
                                  credentialProvider: StaticCredentialProvider([:]))
        XCTAssertNotNil(gateway.currentSessionForTesting())
        let local = try XCTUnwrap(gateway.currentLocalSessionForTesting())
        XCTAssertFalse(local.configuration.waitsForConnectivity)
        XCTAssertEqual(local.configuration.timeoutIntervalForRequest, 30)
        await gateway.shutdown()
    }

    func testToolSessionDoesNotWaitAndBoundsRequestAndResourceTimeouts() throws {
        let coordinator = GatewaySessionCoordinator(
            allowedHosts: [GatewayHostRule(rawValue: "tool.example.test")!])
        defer { coordinator.invalidate() }
        _ = coordinator.makeSession(timeout: 60)

        let tool = try XCTUnwrap(coordinator.toolSession())
        XCTAssertFalse(tool.configuration.waitsForConnectivity)
        XCTAssertEqual(tool.configuration.timeoutIntervalForRequest, 25)
        XCTAssertEqual(tool.configuration.timeoutIntervalForResource, 60)
    }

    func testSessionSelectionRoutesExternalURLByWaitsForConnectivity() throws {
        let coordinator = GatewaySessionCoordinator(
            allowedHosts: [GatewayHostRule(rawValue: "tool.example.test")!])
        defer { coordinator.invalidate() }
        _ = coordinator.makeSession(timeout: 60)

        let externalURL = URL(string: "https://tool.example.test/rss")!
        let toolSession = try XCTUnwrap(coordinator.toolSession())
        let modelSession = try XCTUnwrap(coordinator.session())

        let selectedTool = try XCTUnwrap(
            coordinator.session(for: externalURL, waitsForConnectivity: false))
        let selectedModel = try XCTUnwrap(
            coordinator.session(for: externalURL, waitsForConnectivity: true))

        XCTAssertTrue(selectedTool === toolSession)
        XCTAssertTrue(selectedModel === modelSession)
    }

    func testModelGatewayBuildsTheToolPoolWithFastFailAndBoundedTimeouts() async throws {
        let configuration = ModelGatewayConfiguration(
            allowedUpstreamHosts: ["tool.example.test"],
            upstreamRequestTimeout: 120)
        let gateway = ModelGateway(configuration: configuration,
                                  credentialProvider: StaticCredentialProvider([:]))
        let tool = try XCTUnwrap(gateway.currentToolSessionForTesting())
        XCTAssertFalse(tool.configuration.waitsForConnectivity)
        XCTAssertLessThanOrEqual(tool.configuration.timeoutIntervalForRequest, 25)
        XCTAssertLessThanOrEqual(tool.configuration.timeoutIntervalForResource, 60)
        XCTAssertEqual(tool.configuration.timeoutIntervalForRequest, 25)
        XCTAssertEqual(tool.configuration.timeoutIntervalForResource, 60)
        await gateway.shutdown()
    }

    func testDownstreamDisconnectDuringRetryBackoffInterruptsSleepAndDoesNotRetry() async throws {
        let server = try MockUpstreamServer { _ in
            .full(status: 503,
                  headers: ["content-type": "application/json"],
                  body: Data(#"{"error":"overloaded"}"#.utf8))
        }
        _ = try await server.start()
        addTeardownBlock { server.stop() }

        let url = URL(string: "http://127.0.0.1:\(server.port)/v1/messages")!
        let configuration = ModelGatewayConfiguration(
            allowedUpstreamHosts: ["127.0.0.1:\(server.port)"],
            replaySafeModelEndpoints: [url.absoluteString],
            backoff: ModelGatewayBackoffPolicy(
                initialDelay: 30,
                multiplier: 2,
                maximumDelay: 60,
                jitterFraction: 0,
                maximumAttempts: 3),
            upstreamRequestTimeout: 10)
        let gateway = ModelGateway(
            configuration: configuration,
            credentialProvider: StaticCredentialProvider([
                ModelGatewayCredentialRouting.scope(for: url): Credential(kind: .bearer, value: "test-key"),
            ]))
        defer { Task { await gateway.shutdown() } }

        let request = GatewayRequest(method: "POST", url: url, body: Data(#"{"ok":true}"#.utf8))
        let started = ProcessInfo.processInfo.systemUptime
        let consumer = Task {
            for try await _ in gateway.handle(request) {}
        }

        // Wait for the first 503 attempt to enter the 30s backoff sleep.
        for _ in 0..<40 where server.requestCount < 1 {
            try await Task.sleep(nanoseconds: 25_000_000)
        }
        XCTAssertEqual(server.requestCount, 1)
        try await Task.sleep(nanoseconds: 50_000_000)
        XCTAssertEqual(gateway.metrics().inFlight, 1, "gateway should be in backoff sleep")
        consumer.cancel()
        _ = try? await consumer.value

        // Backoff sleep must abort promptly and never fire a second attempt.
        for _ in 0..<40 where gateway.metrics().inFlight > 0 {
            try await Task.sleep(nanoseconds: 25_000_000)
        }
        let elapsed = ProcessInfo.processInfo.systemUptime - started
        XCTAssertLessThan(elapsed, 2.0, "disconnect during backoff must interrupt sleep immediately")
        XCTAssertEqual(gateway.metrics().inFlight, 0, "inFlight must drain immediately on disconnect")
        XCTAssertEqual(server.requestCount, 1, "must not launch a retry after downstream disconnected")
    }

    func testDownstreamDisconnectOnUnrecordedUpstreamCancelsInFlightTaskImmediately() async throws {
        let server = try MockUpstreamServer { _ in
            .chunked(status: 200,
                     headers: ["content-type": "text/event-stream"],
                     chunks: [Data("data: first\n\n".utf8), Data("data: second\n\n".utf8), Data("data: third\n\n".utf8)],
                     delay: 5.0)
        }
        _ = try await server.start()
        addTeardownBlock { server.stop() }

        let url = URL(string: "http://127.0.0.1:\(server.port)/stream")!
        let configuration = ModelGatewayConfiguration(
            allowedUpstreamHosts: ["127.0.0.1:\(server.port)"],
            upstreamRequestTimeout: 15)
        // responseLog == nil: nothing will ever be recorded for replay/resume.
        let gateway = ModelGateway(
            configuration: configuration,
            credentialProvider: StaticCredentialProvider([
                ModelGatewayCredentialRouting.scope(for: url): Credential(kind: .none, value: ""),
            ]),
            responseLog: nil)
        defer { Task { await gateway.shutdown() } }

        let started = ProcessInfo.processInfo.systemUptime
        let consumer = Task<Bool, Error> {
            for try await chunk in gateway.handle(GatewayRequest(method: "GET", url: url)) {
                if !chunk.body.isEmpty { return true }
            }
            return false
        }
        let sawBody = try await consumer.value
        XCTAssertTrue(sawBody, "consumer must actually receive the first body chunk before disconnecting")
        XCTAssertEqual(server.requestCount, 1)

        for _ in 0..<40 where gateway.metrics().inFlight > 0 {
            try await Task.sleep(nanoseconds: 25_000_000)
        }
        let elapsed = ProcessInfo.processInfo.systemUptime - started
        XCTAssertLessThan(elapsed, 2.0, "unrecorded upstream must cancel promptly when consumer disconnects")
        XCTAssertEqual(gateway.metrics().inFlight, 0)
    }

    func testDownstreamDisconnectOnSensitiveMCPRequestCancelsInFlightTaskEvenWithResponseLog() async throws {
        let server = try MockUpstreamServer { _ in
            .chunked(status: 200,
                     headers: ["content-type": "text/event-stream"],
                     chunks: [Data("data: one\n\n".utf8), Data("data: two\n\n".utf8)],
                     delay: 5.0)
        }
        _ = try await server.start()
        addTeardownBlock { server.stop() }

        let root = FileManager.default.temporaryDirectory
            .appendingPathComponent("pdsh-gw-sensitive-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        addTeardownBlock { try? FileManager.default.removeItem(at: root) }

        let url = URL(string: "http://127.0.0.1:\(server.port)/mcp")!
        let configuration = ModelGatewayConfiguration(
            allowedUpstreamHosts: ["127.0.0.1:\(server.port)"],
            upstreamRequestTimeout: 15)
        let log = try ResponseLog(root: root, quotaBytes: 1024 * 1024)
        let gateway = ModelGateway(
            configuration: configuration,
            credentialProvider: StaticCredentialProvider([
                ModelGatewayCredentialRouting.scope(for: url): Credential(kind: .bearer, value: "mcp-secret"),
            ]),
            responseLog: log)
        defer { Task { await gateway.shutdown() } }

        let request = GatewayRequest(
            method: "POST",
            url: url,
            headers: ["x-mcp-key": ModelGateway.hostManagedHeaderPlaceholder],
            body: Data(#"{"jsonrpc":"2.0","id":1,"method":"tools/list"}"#.utf8))
        let started = ProcessInfo.processInfo.systemUptime
        let consumer = Task<Bool, Error> {
            for try await chunk in gateway.handle(request) {
                if !chunk.body.isEmpty { return true }
            }
            return false
        }
        let sawBody = try await consumer.value
        XCTAssertTrue(sawBody, "consumer must actually receive the first SSE chunk before disconnecting")
        XCTAssertEqual(server.requestCount, 1)

        for _ in 0..<40 where gateway.metrics().inFlight > 0 {
            try await Task.sleep(nanoseconds: 25_000_000)
        }
        let elapsed = ProcessInfo.processInfo.systemUptime - started
        XCTAssertLessThan(elapsed, 2.0, "sensitive MCP stream must cancel upstream on consumer disconnect")
        XCTAssertEqual(gateway.metrics().inFlight, 0)
    }

    // MARK: - helpers

    private func failure(of attempt: UpstreamAttempt) async throws -> Error {
        try await withThrowingTaskGroup(of: Error.self) { group in
            group.addTask {
                var lastError: Error?
                for await event in attempt.events {
                    switch event {
                    case .finished(let error):
                        lastError = error
                    default:
                        break
                    }
                }
                guard let lastError else {
                    throw GatewayTestError.timedOut
                }
                return lastError
            }
            group.addTask {
                try await Task.sleep(nanoseconds: 5_000_000_000)
                throw GatewayTestError.timedOut
            }
            guard let error = try await group.next() else {
                throw GatewayTestError.timedOut
            }
            group.cancelAll()
            return error
        }
    }
}
