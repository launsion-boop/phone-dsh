// SPDX-License-Identifier: MIT
// Regression tests for PhoneDSHLoopback stability, disconnect cancellation,
// keep-alive pipelining, barrier reentrancy, and bounded channel metrics.

import Foundation
import Network
import XCTest
import PhoneDSHWire
@testable import PhoneDSHLoopback

final class LoopbackStabilityRegressionTests: XCTestCase {

    // MARK: - Egress peer-disconnect cancellation

    /// An HTTPEgress double that records stream start and `onTermination`.
    private final class CancellableStreamingEgress: HTTPEgress, @unchecked Sendable {
        let emitInitialHead: Bool
        let started = TestGate()
        let terminated = TestGate()
        let releaseUpstream = TestGate()

        init(emitInitialHead: Bool) {
            self.emitInitialHead = emitInitialHead
        }

        func handle(_ request: HTTPEgressRequest) -> AsyncThrowingStream<HTTPEgressChunk, Error> {
            let emitInitialHead = self.emitInitialHead
            let started = self.started
            let terminated = self.terminated
            let releaseUpstream = self.releaseUpstream
            return AsyncThrowingStream { continuation in
                let task = Task {
                    await started.release()
                    if emitInitialHead {
                        continuation.yield(HTTPEgressChunk(
                            status: 200,
                            headers: ["Content-Type": "text/event-stream"],
                            body: Data("data: hello\n\n".utf8),
                            isFinal: false))
                    }
                    await releaseUpstream.wait()
                    continuation.finish()
                }
                continuation.onTermination = { _ in
                    task.cancel()
                    Task { await terminated.release() }
                }
            }
        }
    }

    func testClientDisconnectCancelsSlowEgressStreamBeforeFirstChunk() async throws {
        let egress = CancellableStreamingEgress(emitInitialHead: false)
        let server = LoopbackServer(routes: LoopbackRoutes(httpEgress: egress))
        let endpoint = try await server.start()
        defer { Task { await server.stop() } }

        let port = UInt16(endpoint.baseURL.port ?? 0)
        let tcp = RawTCPClient(port: port)
        try await tcp.connect()

        let request =
            "POST /v1/http HTTP/1.1\r\n" +
            "Host: 127.0.0.1:\(port)\r\n" +
            "Authorization: Bearer \(endpoint.token)\r\n" +
            "X-PDSH-Target-URL: http://example.test/slow-ttfb\r\n" +
            "X-PDSH-Target-Method: POST\r\n" +
            "Content-Length: 0\r\n\r\n"
        try await tcp.send(Data(request.utf8))

        let didStart = await waitUntil(timeout: 2) { await egress.started.isReleased() }
        XCTAssertTrue(didStart, "upstream egress handler should have started")

        // Peer aborts before the upstream yields its first byte.
        tcp.close()

        let didTerminate = await waitUntil(timeout: 2) { await egress.terminated.isReleased() }
        XCTAssertTrue(didTerminate,
                      "closing the client connection must cancel the upstream egress stream immediately")
        await egress.releaseUpstream.release()
    }

    func testClientDisconnectCancelsMidStreamSSEWithoutBlockingSubsequentRequests() async throws {
        let egress = CancellableStreamingEgress(emitInitialHead: true)
        let server = LoopbackServer(routes: LoopbackRoutes(httpEgress: egress))
        let endpoint = try await server.start()
        defer { Task { await server.stop() } }

        let port = UInt16(endpoint.baseURL.port ?? 0)
        let tcp = RawTCPClient(port: port)
        try await tcp.connect()

        let request =
            "POST /v1/http HTTP/1.1\r\n" +
            "Host: 127.0.0.1:\(port)\r\n" +
            "Authorization: Bearer \(endpoint.token)\r\n" +
            "X-PDSH-Target-URL: http://example.test/sse\r\n" +
            "X-PDSH-Target-Method: POST\r\n" +
            "Content-Length: 0\r\n\r\n"
        try await tcp.send(Data(request.utf8))

        let head = try await tcp.readUntil(Data("\r\n\r\n".utf8), timeout: 3)
        XCTAssertTrue(String(decoding: head, as: UTF8.self).hasPrefix("HTTP/1.1 200"))
        let firstChunk = try await tcp.readUntil(Data("data: hello\n\n\r\n".utf8), timeout: 3)
        XCTAssertFalse(firstChunk.isEmpty)

        // Client disconnects mid-SSE stream while upstream is idle.
        tcp.close()

        let didTerminate = await waitUntil(timeout: 2) { await egress.terminated.isReleased() }
        XCTAssertTrue(didTerminate,
                      "disconnecting mid-SSE must terminate the upstream AsyncThrowingStream")

        // Server stays healthy for subsequent requests.
        let client = TestHTTPClient(endpoint: endpoint)
        let (helloResponse, _) = try await client.send("GET", "/v1/hello")
        XCTAssertEqual(helloResponse.statusCode, 200)
        await egress.releaseUpstream.release()
    }

    func testPipelinedKeepAliveRequestsSurviveEgressPeerWatch() async throws {
        let echo = EchoHTTPEgress()
        let server = LoopbackServer(routes: LoopbackRoutes(httpEgress: echo))
        let endpoint = try await server.start()
        defer { Task { await server.stop() } }

        let port = UInt16(endpoint.baseURL.port ?? 0)
        let tcp = RawTCPClient(port: port)
        defer { tcp.close() }
        try await tcp.connect()

        func makeRequest(_ body: String) -> Data {
            let bytes = Data(body.utf8)
            let head =
                "POST /v1/http HTTP/1.1\r\n" +
                "Host: 127.0.0.1:\(port)\r\n" +
                "Authorization: Bearer \(endpoint.token)\r\n" +
                "X-PDSH-Target-URL: http://example.test/echo\r\n" +
                "X-PDSH-Target-Method: POST\r\n" +
                "Content-Length: \(bytes.count)\r\n\r\n"
            var wire = Data(head.utf8)
            wire.append(bytes)
            return wire
        }

        // Send both requests in a single write so request #2 bytes are already
        // on the socket while response #1 streams through `writeEgress`.
        var pipelined = makeRequest("first-body")
        pipelined.append(makeRequest("second-body"))
        try await tcp.send(pipelined)

        func readChunkedResponse() async throws -> Data {
            let head = try await tcp.readUntil(Data("\r\n\r\n".utf8), timeout: 3)
            XCTAssertTrue(String(decoding: head, as: UTF8.self).hasPrefix("HTTP/1.1 200"))
            var body = Data()
            while true {
                let line = try await tcp.readUntil(Data("\r\n".utf8), timeout: 3)
                let sizeText = String(decoding: line, as: UTF8.self)
                    .trimmingCharacters(in: .whitespacesAndNewlines)
                let size = Int(sizeText, radix: 16) ?? -1
                XCTAssertGreaterThanOrEqual(size, 0)
                if size == 0 {
                    _ = try await tcp.readExactly(2, timeout: 3)
                    return body
                }
                let chunk = try await tcp.readExactly(size + 2, timeout: 3)
                body.append(chunk.prefix(size))
            }
        }

        let first = try await readChunkedResponse()
        let second = try await readChunkedResponse()
        XCTAssertEqual(String(decoding: first, as: UTF8.self), "first-body")
        XCTAssertEqual(String(decoding: second, as: UTF8.self), "second-body")
    }

    // MARK: - LoopbackServer stop & restart lifecycle

    func testLoopbackServerStopInvalidatesForwarderAndRestartsCleanly() async throws {
        let upstream = try await TinyHTTPServer.start(responseBody: Data("{\"ok\":true}".utf8))
        defer { upstream.stop() }

        let server = LoopbackServer(routes: LoopbackRoutes(
            mcpBaseURL: URL(string: "http://127.0.0.1:\(upstream.port)")!))
        let endpoint1 = try await server.start()
        let client1 = TestHTTPClient(endpoint: endpoint1)
        let (res1, _) = try await client1.send("GET", "/mcp")
        XCTAssertEqual(res1.statusCode, 200)

        await server.stop()

        let endpoint2 = try await server.start()
        defer { Task { await server.stop() } }
        let client2 = TestHTTPClient(endpoint: endpoint2)
        let (res2, body2) = try await client2.send("GET", "/mcp")
        XCTAssertEqual(res2.statusCode, 200)
        XCTAssertEqual(String(decoding: body2, as: UTF8.self), "{\"ok\":true}")
    }

    // MARK: - ChannelServer barrier reentrancy, cancellation & bounded metrics

    /// A ChannelSocket that can pause one outbound `VFS_ACK` send on a gate to
    /// deterministically exercise actor reentrancy in `flushSatisfiedBarriers`.
    private final class GatedAckSocket: ChannelSocket, @unchecked Sendable {
        private let inner = MockChannelSocket()
        private let lock = NSLock()
        private var armed = false
        let sendEntered = TestGate()
        let allowSend = TestGate()

        func armPauseOnNextVfsAck() {
            lock.lock()
            armed = true
            lock.unlock()
        }

        func push(_ data: Data) { inner.push(data) }
        func sentFrames() -> [Frame] { inner.sentFrames() }

        func receiveChannelMessage() async throws -> Data? {
            try await inner.receiveChannelMessage()
        }

        func sendChannelMessage(_ data: Data) async throws {
            var decoder = FrameDecoder()
            let frames = (try? decoder.feed(data)) ?? []
            let shouldPause: Bool = lock.withLock {
                guard armed, frames.contains(where: { $0.type == .vfsAck }) else { return false }
                armed = false
                return true
            }
            if shouldPause {
                await sendEntered.release()
                await allowSend.wait()
            }
            try await inner.sendChannelMessage(data)
        }

        func closeChannel(code: Int) async {
            await inner.closeChannel(code: code)
        }
    }

    func testChannelServerBarrierReentrancyDoesNotStrandEarlierUnsatisfiedBarrier() async throws {
        let socket = GatedAckSocket()
        let log = RecordingWorkspaceLog(nextMseq: 6)
        let state = ChannelHostState(ackedMseq: 5, durableMseq: 0)
        let server = ChannelServer(socket: socket,
                                   state: state,
                                   handler: RecordingChannelHandler(workspaceLog: log),
                                   workspaceLog: log,
                                   ackCoalescingInterval: 0.001)
        let runTask = Task { await server.run() }
        defer {
            runTask.cancel()
            Task { await server.close() }
        }

        // Wait for host HELLO and workspace log subscription.
        let ready = await waitUntil(timeout: 2) {
            let subs = await log.subscriberCount
            return socket.sentFrames().contains { $0.type == .hello } && subs > 0
        }
        XCTAssertTrue(ready)

        let workerHello = try workerHelloPayload(state: state, lastMseq: 5)
        socket.push(try encodeJSONFrame(.hello, seq: 1, value: workerHello))

        // Barrier 1: epochFsync@5 (currently unsatisfied since durableMseq == 0).
        let fsyncBarrier = try VfsBarrierBody(wantLevel: .epochFsync, uptoMseq: 5).encoded()
        socket.push(try encodedFrame(.vfsBarrier, seq: 2, payload: fsyncBarrier))

        // Arm the socket so the write@5 barrier ack pauses mid-send.
        socket.armPauseOnNextVfsAck()

        // Barrier 2: write@5 (immediately satisfied since ackedMseq == 5).
        // While sending write@5, fsyncBarrier sits in `remaining`.
        let writeBarrier = try VfsBarrierBody(wantLevel: .write, uptoMseq: 5).encoded()
        socket.push(try encodedFrame(.vfsBarrier, seq: 3, payload: writeBarrier))

        let paused = await waitUntil(timeout: 2) { await socket.sendEntered.isReleased() }
        XCTAssertTrue(paused, "write barrier ack should pause mid-send")

        // Now deliver level-2 durability while write@5 is suspended in deliverAck.
        await log.emit(level: .epochFsync, uptoMseq: 5)
        try? await Task.sleep(nanoseconds: 15_000_000)

        // Release the paused send: fsyncBarrier MUST still be flushed instead
        // of remaining stranded in `barriers` after re-insertion.
        await socket.allowSend.release()

        let sawLevel2AckCount = await waitUntil(timeout: 2) {
            let acks = socket.sentFrames()
                .filter { $0.type == .vfsAck }
                .compactMap { try? VfsAckBody.decode($0.payload) }
            // Expect at least 2 level-2 acks: one from the log epochFsync flush
            // and one from the satisfied epochFsync barrier (or barrier flush).
            let level2 = acks.filter { $0.level == .epochFsync && $0.uptoMseq == 5 }
            let level1 = acks.filter { $0.level == .write && $0.uptoMseq == 5 }
            return level1.count >= 1 && level2.count >= 2
        }
        XCTAssertTrue(sawLevel2AckCount,
                      "earlier epochFsync barrier must be flushed after becoming satisfied during another barrier's send")
    }

    func testChannelServerWaitUntilAckedHonorsTaskCancellationImmediately() async throws {
        let socket = MockChannelSocket()
        let state = ChannelHostState(ackedMseq: 0, durableMseq: 0)
        let server = ChannelServer(socket: socket, state: state, handler: RecordingChannelHandler())

        let started = ContinuousClock.now
        let waitTask = Task {
            try await server.waitUntilAcked(99, timeout: 60)
        }
        try? await Task.sleep(for: .milliseconds(25))
        waitTask.cancel()

        do {
            try await waitTask.value
            XCTFail("expected CancellationError")
        } catch is CancellationError {
            // Expected.
        }
        let elapsed = ContinuousClock.now - started
        XCTAssertLessThan(elapsed, .seconds(2),
                          "waitUntilAcked must exit immediately on task cancellation instead of spinning until timeout")
    }

    func testChannelServerRoundTripSamplesAreBounded() async throws {
        let socket = MockChannelSocket()
        let state = ChannelHostState()
        let server = ChannelServer(socket: socket, state: state, handler: RecordingChannelHandler())
        let runTask = Task { await server.run() }
        defer {
            runTask.cancel()
            Task { await server.close() }
        }

        let gotHello = await waitUntil(timeout: 2) {
            socket.sentFrames().contains { $0.type == .hello }
        }
        XCTAssertTrue(gotHello)
        socket.push(try encodeJSONFrame(.hello, seq: 1,
                                        value: try workerHelloPayload(state: state, lastMseq: 0)))

        let head = ApiRequestHead(method: "GET", path: "/ping")
        for index in 0..<300 {
            let stream = try await server.sendAPIRequest(head: head)
            let reqID = UInt32(index + 1)
            let endPayload = try ApiEndFrame(reqID: reqID).encoded()
            socket.push(try encodedFrame(.apiEnd, seq: UInt64(index + 2), payload: endPayload))
            for await _ in stream {}
        }

        let metrics = await server.currentMetrics()
        XCTAssertEqual(metrics.roundTripSamplesMillis.count, 256,
                       "roundTripSamplesMillis must remain bounded to 256 samples across long sessions")
    }
}
