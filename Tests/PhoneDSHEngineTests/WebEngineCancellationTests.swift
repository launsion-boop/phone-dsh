// SPDX-License-Identifier: MIT
// PhoneDSHEngine tests: cancelling a page load or a boot-ready wait must settle
// the pending continuation instead of leaking it (P04 lifecycle).
//
// `performLoad` and `waitForBootReady` arm a continuation plus a timeout task.
// Before the cancellation handler existed, cancelling the calling task left the
// continuation unresumed and the navigation slot occupied: the cancelled caller
// never returned, `stopLoading` was never called, and a later load raced the
// stale continuation. These tests drive the real WKWebView and the real stub
// origin; they never assert on internals.

import AppKit
import Foundation
import XCTest
import PhoneDSHEngine

final class WebEngineCancellationTests: XCTestCase {
    private var servers: [StubLoopbackServer] = []
    private var engines: [WebEngine] = []

    override func setUp() {
        super.setUp()
        onMain { _ = NSApplication.shared }
    }

    override func tearDown() {
        let engines = self.engines
        onMain {
            for engine in engines {
                engine.shutdown()
            }
        }
        self.engines.removeAll()
        for server in servers {
            server.stop()
        }
        servers.removeAll()
        super.tearDown()
    }

    // MARK: - Helpers

    private func makeServer(mode: StubLoopbackServer.BootMode = .direct) throws
        -> StubLoopbackServer {
        let server = try StubLoopbackServer(bootMode: mode)
        try server.start()
        servers.append(server)
        return server
    }

    private func makeEngine(origin: URL) -> WebEngine {
        let configuration = WebEngineConfiguration(origin: origin,
                                                   imagePath: "/image/base",
                                                   token: "test-token",
                                                   bootTimeout: 20)
        let engine = onMain { WebEngine(configuration: configuration) }
        engines.append(engine)
        return engine
    }

    private func url(_ server: StubLoopbackServer, path: String) throws -> URL {
        try XCTUnwrap(URL(string: server.baseURL.absoluteString + path))
    }

    /// Pumps the main run loop until the stub origin saw a request with `prefix`.
    private func waitForRecordedPath(_ server: StubLoopbackServer,
                                     prefix: String,
                                     timeout: TimeInterval = 10) -> Bool {
        let deadline = Date().addingTimeInterval(timeout)
        while Date() < deadline {
            if server.recordedPaths.contains(where: { $0.hasPrefix(prefix) }) {
                return true
            }
            RunLoop.current.run(until: Date().addingTimeInterval(0.05))
        }
        return server.recordedPaths.contains(where: { $0.hasPrefix(prefix) })
    }

    private func waitForRunLoop(_ seconds: TimeInterval) {
        let deadline = Date().addingTimeInterval(seconds)
        while Date() < deadline {
            RunLoop.current.run(until: min(deadline,
                                           Date().addingTimeInterval(0.05)))
        }
    }

    private func startLoad(_ engine: WebEngine, _ pageURL: URL)
        -> (task: Task<Void, Never>, expectation: XCTestExpectation,
            result: LockedBox<Result<Void, Error>>) {
        let finished = expectation(description: "load returned")
        let result = LockedBox<Result<Void, Error>>()
        let task = Task {
            do {
                try await engine.load(pageURL)
                result.value = .success(())
            } catch {
                result.value = .failure(error)
            }
            finished.fulfill()
        }
        return (task, finished, result)
    }

    // MARK: - Load cancellation

    /// A task that is already cancelled must fail fast and must not reach the
    /// origin at all: the load is refused before the continuation is armed.
    func testLoadRefusesAnAlreadyCancelledTaskWithoutNavigating() throws {
        let server = try makeServer()
        let engine = makeEngine(origin: server.baseURL)
        let pageURL = try url(server, path: "/index.html")
        let result = LockedBox<Result<Void, Error>>()
        let finished = expectation(description: "load returned")
        let task = Task {
            // Cancel the calling task before the load body runs, so the outcome
            // does not depend on navigation timing.
            withUnsafeCurrentTask { $0?.cancel() }
            do {
                try await engine.load(pageURL)
                result.value = .success(())
            } catch {
                result.value = .failure(error)
            }
            finished.fulfill()
        }
        wait(for: [finished], timeout: 5)
        withExtendedLifetime(task) {}

        guard case .failure(let error)? = result.value else {
            return XCTFail("a cancelled task must not complete the load")
        }
        XCTAssertTrue(error is CancellationError,
                      "expected CancellationError, got \(error)")
        waitForRunLoop(0.2)
        XCTAssertTrue(server.recordedPaths.isEmpty,
                      "a refused load must not request anything: \(server.recordedPaths)")
    }

    /// Cancelling a navigation that is genuinely in flight must resume the
    /// continuation with `CancellationError` promptly, and the engine must
    /// still accept the next load (no leftover pending navigation).
    func testCancellingInFlightNavigationSettlesTheLoadAndFreesTheEngine() throws {
        let server = try makeServer()
        let engine = makeEngine(origin: server.baseURL)
        let hangURL = try url(server, path: "/hang")

        let load = startLoad(engine, hangURL)
        XCTAssertTrue(waitForRecordedPath(server, prefix: "/hang"),
                      "the navigation should reach the origin before it is cancelled")
        load.task.cancel()
        wait(for: [load.expectation], timeout: 5)

        guard case .failure(let error)? = load.result.value else {
            return XCTFail("a cancelled navigation must not report success")
        }
        XCTAssertTrue(error is CancellationError,
                      "expected CancellationError, got \(error)")

        // The cancelled navigation must not occupy the slot: the next load is a
        // normal navigation, not a `navigationSuperseded` race. Let the runloop
        // deliver WebKit's own `-999` for the stopped navigation first.
        waitForRunLoop(1.0)
        let pageURL = try url(server, path: "/index.html")
        let followUp = startLoad(engine, pageURL)
        wait(for: [followUp.expectation], timeout: 20)
        guard case .success? = followUp.result.value else {
            return XCTFail("the load after a cancellation failed: \(String(describing: followUp.result.value))")
        }
        XCTAssertTrue(waitForRecordedPath(server, prefix: "/index.html"))
    }

    /// A cancelled boot-ready wait must resume with `CancellationError` instead
    /// of waiting for the full boot timeout.
    func testCancellingBootReadyWaitFailsFast() throws {
        // `neverReady` finishes navigation but never reports boot-ready, so the
        // wait can only end by cancellation (or by the 20 s boot timeout).
        let server = try makeServer(mode: .neverReady)
        let engine = makeEngine(origin: server.baseURL)
        let configuration = WebEngineConfiguration(origin: server.baseURL,
                                                   imagePath: "/image/base",
                                                   token: "test-token",
                                                   bootTimeout: 20)
        let result = LockedBox<Result<Void, Error>>()
        let finished = expectation(description: "bootWorker returned")
        let task = Task {
            do {
                try await engine.bootWorker(configuration)
                result.value = .success(())
            } catch {
                result.value = .failure(error)
            }
            finished.fulfill()
        }
        XCTAssertTrue(waitForRecordedPath(server, prefix: "/index.html"),
                      "the page should load before the boot wait is cancelled")
        waitForRunLoop(0.5)
        task.cancel()
        wait(for: [finished], timeout: 5)
        withExtendedLifetime(task) {}

        guard case .failure(let error)? = result.value else {
            return XCTFail("a cancelled boot wait must not report success")
        }
        XCTAssertTrue(error is CancellationError,
                      "expected CancellationError, got \(error)")
    }
}
