// SPDX-License-Identifier: MIT
import Foundation
import XCTest
@testable import PhoneDSHADB

// MARK: - Test double

/// Checker that throws the scripted failures in order and then succeeds. Every
/// call is recorded so a test can prove `.unreachable` is not retried.
private final class TVScriptedConnectionChecker: TVConnectionChecking, @unchecked Sendable {
    private let lock = NSLock()
    private var pendingFailures: [ADBFailure]
    private let result: TVDeviceSummary
    private var dialed: [(host: String, port: UInt16)] = []

    init(failures: [ADBFailure] = [], result: TVDeviceSummary) {
        self.pendingFailures = failures
        self.result = result
    }

    var callCount: Int {
        lock.withLock { dialed.count }
    }

    var endpoints: [(host: String, port: UInt16)] {
        lock.withLock { dialed }
    }

    func summary(host: String, port: UInt16) async throws -> TVDeviceSummary {
        let failure: ADBFailure? = lock.withLock {
            dialed.append((host, port))
            return pendingFailures.isEmpty ? nil : pendingFailures.removeFirst()
        }
        if let failure { throw failure }
        return result
    }
}

/// Slow checker: waits, optionally reports that the key was offered (the
/// device's Allow prompt is up), waits again, then succeeds.
private struct TVSlowHandshakeChecker: TVConnectionChecking {
    let offersKey: Bool
    let result: TVDeviceSummary

    func summary(host: String, port: UInt16) async throws -> TVDeviceSummary {
        try await Task.sleep(for: .milliseconds(150))
        if offersKey { ADBHandshakeObserver.keyOffered?() }
        try await Task.sleep(for: .milliseconds(1_900))
        return result
    }
}

/// Returns one fixed shell result, recording the command it was asked to run.
private final class TVFixedShellExecutor: ADBCommandExecuting, @unchecked Sendable {
    private let result: ADBShellResult
    private let lock = NSLock()
    private var recorded: [String] = []
    private var recordedTimeouts: [TimeInterval] = []

    init(result: ADBShellResult) { self.result = result }

    var commands: [String] { lock.withLock { recorded } }
    var timeouts: [TimeInterval] { lock.withLock { recordedTimeouts } }

    func shell(endpoint: ADBEndpoint, command: String, timeout: TimeInterval,
               outputLimit: Int) async throws -> ADBShellResult {
        lock.withLock {
            recorded.append(command)
            recordedTimeouts.append(timeout)
        }
        return result
    }
}

// MARK: - Tests

final class TVConnectorTests: XCTestCase {
    private let sampleSummary = TVDeviceSummary(
        model: "XBR-55X90J", release: "11", display: "3840x2160",
        serial: "TV-SERIAL-0001", mac: "02:00:00:00:00:01")

    func testRetriesUnauthorizedThenReportsConnected() async throws {
        let (directory, _, _) = try makeIsolatedDirectory()
        let checker = TVScriptedConnectionChecker(
            failures: [ADBFailure("authorize the TV", kind: .unauthorized),
                       ADBFailure("still unauthorized", kind: .unauthorized)],
            result: sampleSummary)
        let connector = TVConnector(checker: checker, directory: directory,
                                    authorizeTimeout: .seconds(10),
                                    retryInterval: .milliseconds(20))

        let phases = await collectPhases(connector.connect(host: "192.0.2.70", port: 5555))

        XCTAssertEqual(phases.first, .probing)
        XCTAssertEqual(phases.last, .connected(sampleSummary.model))
        XCTAssertEqual(phases.count, 4, "probing + two authorization waits + connected")

        let authorizationWaits = phases.compactMap { phase -> Duration? in
            guard case .awaitingAuthorization(let elapsed) = phase else { return nil }
            return elapsed
        }
        XCTAssertFalse(authorizationWaits.isEmpty,
                       "an unauthorized attempt must surface awaitingAuthorization")
        XCTAssertTrue(authorizationWaits.allSatisfy { $0 >= .zero })

        XCTAssertFalse(phases.contains { phase in
            if case .failed = phase { return true }
            return false
        }, "a recovering attempt must not end in a failed phase")

        XCTAssertEqual(checker.callCount, 3)
        XCTAssertEqual(checker.endpoints.map { "\($0.host):\($0.port)" },
                       Array(repeating: "192.0.2.70:5555", count: 3))
    }

    /// The 21:25 log: a just-woken TV missed two 5 s TCP connects and answered
    /// the third in ~100 ms. The connector retries inside its reach window,
    /// reports `.probing` (never "tap Allow") and ends connected.
    func testUnreachableIsRetriedInsideTheReachWindowThenConnects() async throws {
        let (directory, _, _) = try makeIsolatedDirectory()
        let checker = TVScriptedConnectionChecker(
            failures: [ADBFailure("ADB connection timed out", kind: .unreachable),
                       ADBFailure("ADB connection timed out", kind: .unreachable)],
            result: sampleSummary)
        let connector = TVConnector(checker: checker, directory: directory,
                                    authorizeTimeout: .seconds(10),
                                    retryInterval: .milliseconds(20),
                                    reachRetryWindow: .seconds(5))

        let phases = await collectPhases(connector.connect(host: "192.0.2.72", port: 5555))

        XCTAssertEqual(phases, [.probing, .probing, .probing, .connected(sampleSummary.model)])
        XCTAssertEqual(checker.callCount, 3)
        XCTAssertEqual(directory.records().count, 1)
    }

    func testUnreachableEndsAttemptWithoutRetry() async throws {
        let (directory, _, _) = try makeIsolatedDirectory()
        let checker = TVScriptedConnectionChecker(
            failures: [ADBFailure("no route to host", kind: .unreachable)],
            result: sampleSummary)
        let connector = TVConnector(checker: checker, directory: directory,
                                    authorizeTimeout: .seconds(10),
                                    retryInterval: .milliseconds(20),
                                    reachRetryWindow: .zero)

        let phases = await collectPhases(connector.connect(host: "192.0.2.71", port: 5555))

        XCTAssertEqual(phases.count, 2)
        XCTAssertEqual(phases.first, .probing)
        guard case .some(.failed(let kind, let message)) = phases.last else {
            XCTFail("expected a failed phase, got \(String(describing: phases.last))")
            return
        }
        XCTAssertEqual(kind, .unreachable)
        XCTAssertEqual(message, "no route to host")
        XCTAssertEqual(checker.callCount, 1, "an exhausted reach window fails on the first miss")
        XCTAssertTrue(directory.records().isEmpty)
    }

    func testConnectedAttemptWritesRecordToDirectory() async throws {
        let (directory, defaults, _) = try makeIsolatedDirectory()
        let checker = TVScriptedConnectionChecker(result: sampleSummary)
        let connector = TVConnector(checker: checker, directory: directory,
                                    authorizeTimeout: .seconds(10),
                                    retryInterval: .milliseconds(20))

        let phases = await collectPhases(connector.connect(host: "192.0.2.72", port: 6095))

        XCTAssertEqual(phases.last, .connected(sampleSummary.model))

        let records = directory.records()
        XCTAssertEqual(records.count, 1)
        let record = try XCTUnwrap(records.first { $0.serial == sampleSummary.serial })
        XCTAssertEqual(record.model, sampleSummary.model)
        XCTAssertEqual(record.host, "192.0.2.72")
        XCTAssertEqual(record.port, 6095)
        XCTAssertEqual(record.mac, sampleSummary.mac)
        XCTAssertEqual(record.lastSeen.timeIntervalSinceNow, 0, accuracy: 10)
        XCTAssertEqual(directory.lastEndpoint()?.host, "192.0.2.72")
        XCTAssertEqual(directory.lastEndpoint()?.port, 6095)

        XCTAssertNotNil(defaults.data(forKey: "phone-dsh.tv-discovery.devices.v1"))
        XCTAssertNotNil(defaults.data(forKey: "phone-dsh.tv-discovery.last-endpoint.v1"))
    }

    func testCheckerAcceptsNonZeroExitWhenOnlyOptionalFieldsAreMissing() async throws {
        // No wlan0 and no `ip`: the last command in the chain exits 1, but the
        // identity properties are readable, so the TV must still connect.
        let stdout = "\nXBR-55X90J\n11\nPhysical size: 3840x2160\n"
        let executor = TVFixedShellExecutor(
            result: ADBShellResult(stdout: Data(stdout.utf8),
                                   stderr: Data("ip: not found".utf8), exitCode: 1))

        let summary = try await ADBShellTVChecker(executor: executor)
            .summary(host: "192.0.2.73", port: 5555)

        XCTAssertEqual(summary.model, "XBR-55X90J")
        XCTAssertEqual(summary.release, "11")
        XCTAssertEqual(summary.display, "3840x2160")
        XCTAssertTrue(summary.serial.isEmpty, "an empty ro.serialno is not a connection failure")
        XCTAssertNil(summary.mac)
    }

    func testCheckerRejectsAnEmptyIdentity() async {
        let executor = TVFixedShellExecutor(
            result: ADBShellResult(stdout: Data(), stderr: Data("closed".utf8), exitCode: 1))

        do {
            _ = try await ADBShellTVChecker(executor: executor)
                .summary(host: "192.0.2.74", port: 5555)
            XCTFail("a probe with no identity must not report a connected TV")
        } catch let failure as ADBFailure {
            XCTAssertEqual(failure.kind, .device)
        } catch {
            XCTFail("unexpected error: \(error)")
        }
    }

    func testConnectorKeepsSingleConnectionOpenForFullAuthorizeTimeout() async throws {
        let (directory, _, _) = try makeIsolatedDirectory()
        let stdout = "TV-SERIAL-0002\nMiTV-ASTP0\n9\nPhysical size: 1920x1080\n"
        let executor = TVFixedShellExecutor(
            result: ADBShellResult(stdout: Data(stdout.utf8), stderr: Data(), exitCode: 0))
        let checker = ADBShellTVChecker(executor: executor)
        let connector = TVConnector(checker: checker, directory: directory,
                                    authorizeTimeout: .seconds(90),
                                    retryInterval: .seconds(2))

        let phases = await collectPhases(connector.connect(host: "192.0.2.75", port: 5555))

        XCTAssertEqual(phases.last, .connected("MiTV-ASTP0"))
        XCTAssertEqual(executor.timeouts.count, 1)
        XCTAssertGreaterThanOrEqual(executor.timeouts[0], 85,
                                    "must hold one TCP connection open across the authorization wait instead of tearing it down every 4s")
    }

    // MARK: Helpers

    /// A per-test `UserDefaults` suite; nothing is written to `.standard`.
    /// Device log 2026-12-17: a slow / still-connecting host must never be
    /// labelled "tap Allow"; only an offered key (prompt on screen) may.
    func testAllowPromptIsShownOnlyAfterTheKeyIsOffered() async throws {
        let (directory, _, _) = try makeIsolatedDirectory()
        func waits(offersKey: Bool) async -> Int {
            let connector = TVConnector(checker: TVSlowHandshakeChecker(offersKey: offersKey, result: sampleSummary),
                                        directory: directory, authorizeTimeout: .seconds(10),
                                        retryInterval: .milliseconds(20))
            let phases = await collectPhases(connector.connect(host: "192.0.2.71", port: 5555))
            XCTAssertEqual(phases.last, .connected(sampleSummary.model))
            return phases.filter { if case .awaitingAuthorization = $0 { return true }; return false }.count
        }
        let silent = await waits(offersKey: false)
        XCTAssertEqual(silent, 0, "no Allow hint before the device shows its prompt")
        let prompted = await waits(offersKey: true)
        XCTAssertGreaterThan(prompted, 0, "the Allow hint appears once the key is offered")
    }

    private func makeIsolatedDirectory() throws
        -> (directory: TVDeviceDirectory, defaults: UserDefaults, suite: String) {
        let suite = "phone-dsh.tv-connector-tests." + UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defaults.removePersistentDomain(forName: suite)
        addTeardownBlock {
            defaults.removePersistentDomain(forName: suite)
        }
        return (TVDeviceDirectory(defaults: defaults), defaults, suite)
    }

    /// Drains the phase stream, giving up after `timeout` so an implementation
    /// that never terminates fails the assertions instead of hanging the suite.
    private func collectPhases(_ stream: AsyncStream<TVConnectPhase>,
                               timeout: Duration = .seconds(10)) async -> [TVConnectPhase] {
        await withTaskGroup(of: (finished: Bool, phases: [TVConnectPhase]).self) { group in
            group.addTask {
                var phases: [TVConnectPhase] = []
                for await phase in stream {
                    phases.append(phase)
                }
                return (finished: true, phases: phases)
            }
            group.addTask {
                try? await Task.sleep(for: timeout)
                return (finished: false, phases: [])
            }
            while let result = await group.next() {
                group.cancelAll()
                return result.finished ? result.phases : []
            }
            return []
        }
    }
}
