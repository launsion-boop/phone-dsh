// SPDX-License-Identifier: MIT
import Foundation

/// Identity and display information read from a connected Android TV.
public struct TVDeviceSummary: Hashable, Sendable {
    public let model: String
    public let release: String
    public let display: String
    public let serial: String
    public let mac: String?

    public init(model: String, release: String, display: String, serial: String, mac: String? = nil) {
        self.model = model
        self.release = release
        self.display = display
        self.serial = serial
        self.mac = mac
    }
}

/// Progress of one TV connection attempt, from probing through authorization
/// to the final identity.
public enum TVConnectPhase: Equatable, Sendable {
    case idle
    case probing
    case awaitingAuthorization(elapsed: Duration)
    case connected(String)
    case failed(kind: ADBFailureKind, message: String)
}

/// Reads device identity over a live ADB connection.
public protocol TVConnectionChecking: Sendable {
    func summary(host: String, port: UInt16) async throws -> TVDeviceSummary
    func summary(host: String, port: UInt16, timeout: TimeInterval) async throws -> TVDeviceSummary
}

public extension TVConnectionChecking {
    func summary(host: String, port: UInt16, timeout: TimeInterval) async throws -> TVDeviceSummary {
        try await summary(host: host, port: port)
    }
}

/// Reads the TV's summary in one ADB shell round trip: serial, model, Android
/// release, panel size and the wlan0 MAC address.
public struct ADBShellTVChecker: TVConnectionChecking {
    /// `; true` keeps a TV without `wlan0` (or with a restricted `ip`) from
    /// failing the probe on exit status alone: the identity fields below decide
    /// whether this really is a readable ADB device.
    private static let command = "getprop ro.serialno; getprop ro.product.model; "
        + "getprop ro.build.version.release; wm size; ip link show wlan0 2>/dev/null; true"

    private let executor: any ADBCommandExecuting

    public init(executor: any ADBCommandExecuting = ADBClient()) {
        self.executor = executor
    }

    public func summary(host: String, port: UInt16) async throws -> TVDeviceSummary {
        try await summary(host: host, port: port, timeout: 90)
    }

    public func summary(host: String, port: UInt16, timeout: TimeInterval) async throws -> TVDeviceSummary {
        let endpoint = try ADBEndpoint(host: host, port: port)
        let boundedTimeout = max(1, min(timeout, 300))
        let result = try await executor.shell(endpoint: endpoint, command: Self.command,
                                              timeout: boundedTimeout, outputLimit: 65_536)
        // The exit status only covers the final command in the chain. A TV that
        // exposes no `wlan0`, or restricts `ip`, still answers the identity
        // properties, so the parsed identity decides instead of the status.
        let summary = Self.parse(result.stdout)
        guard !summary.serial.isEmpty || !summary.model.isEmpty else {
            let stderr = String(decoding: result.stderr, as: UTF8.self)
                .trimmingCharacters(in: .whitespacesAndNewlines)
            let detail = stderr.isEmpty ? "" : ": " + String(stderr.prefix(200))
            throw ADBFailure("Device information command returned no identity (exit \(result.exitCode))\(detail)",
                             kind: .device)
        }
        return summary
    }

    /// Line 1 is the serial, line 2 the model and line 3 the release. `wm size`
    /// and `ip link` are found by keyword because they print variable headers.
    /// Unreadable optional fields (display, MAC) become empty/nil rather than
    /// failing the whole connection.
    static func parse(_ stdout: Data) -> TVDeviceSummary {
        let normalized = String(decoding: stdout, as: UTF8.self)
            .replacingOccurrences(of: "\r\n", with: "\n")
            .replacingOccurrences(of: "\r", with: "\n")
        let lines = normalized.split(separator: "\n", omittingEmptySubsequences: false).map {
            $0.trimmingCharacters(in: .whitespacesAndNewlines)
        }
        func line(at index: Int) -> String {
            index < lines.count ? lines[index] : ""
        }
        let display = lines.lazy.compactMap { self.physicalSize(in: $0) }.first ?? ""
        let mac = lines.lazy.compactMap { self.macAddress(in: $0) }.first
        return TVDeviceSummary(model: line(at: 1), release: line(at: 2), display: display,
                               serial: line(at: 0), mac: mac)
    }

    private static func physicalSize(in line: String) -> String? {
        guard let marker = line.range(of: "Physical size:", options: .caseInsensitive) else {
            return nil
        }
        let value = line[marker.upperBound...].trimmingCharacters(in: .whitespacesAndNewlines)
        return value.isEmpty ? nil : value
    }

    private static func macAddress(in line: String) -> String? {
        guard let marker = line.range(of: "link/ether", options: .caseInsensitive),
              let token = line[marker.upperBound...].split(whereSeparator: { $0.isWhitespace }).first
        else { return nil }
        let octets = token.split(separator: ":", omittingEmptySubsequences: false)
        guard octets.count == 6,
              octets.allSatisfy({ $0.count == 2 && $0.allSatisfy { $0.isHexDigit } }) else {
            return nil
        }
        return String(token)
    }
}

/// Drives one connection attempt and waits for the TV's debugging authorization.
///
/// The checker is retried while ADB reports `.unauthorized`; every other failure
/// ends the attempt immediately. A successful attempt writes the identity to the
/// ``TVDeviceDirectory`` before reporting `.connected`.
public actor TVConnector {
    private nonisolated let checker: any TVConnectionChecking
    private nonisolated let directory: TVDeviceDirectory
    private nonisolated let authorizeTimeout: Duration
    private nonisolated let retryInterval: Duration
    private nonisolated let reachRetryWindow: Duration

    /// - Parameter reachRetryWindow: how long an `.unreachable` TCP start keeps
    ///   being retried. A TV that just woke, or a phone whose Wi-Fi path is
    ///   still warming up, routinely misses the first 5 s connect and answers
    ///   the next one in ~100 ms; failing on the first miss made the user
    ///   restart the whole connect.
    public init(checker: any TVConnectionChecking = ADBShellTVChecker(),
                directory: TVDeviceDirectory = .shared,
                authorizeTimeout: Duration = .seconds(90),
                retryInterval: Duration = .seconds(2),
                reachRetryWindow: Duration = .seconds(20)) {
        self.checker = checker
        self.directory = directory
        self.authorizeTimeout = authorizeTimeout
        self.retryInterval = retryInterval
        self.reachRetryWindow = reachRetryWindow
    }

    /// Starts a connection attempt. Cancelling the returned stream (or dropping
    /// it, which terminates the stream) cancels the internal task.
    public nonisolated func connect(host: String, port: UInt16) -> AsyncStream<TVConnectPhase> {
        let checker = self.checker
        let directory = self.directory
        let authorizeTimeout = self.authorizeTimeout
        let retryInterval = self.retryInterval
        let reachRetryWindow = self.reachRetryWindow
        return AsyncStream { continuation in
            let task = Task {
                await TVConnector.run(host: host, port: port, checker: checker,
                                      directory: directory, authorizeTimeout: authorizeTimeout,
                                      retryInterval: retryInterval, reachRetryWindow: reachRetryWindow,
                                      continuation: continuation)
            }
            continuation.onTermination = { _ in task.cancel() }
        }
    }

    private static func run(host: String, port: UInt16, checker: any TVConnectionChecking,
                            directory: TVDeviceDirectory, authorizeTimeout: Duration,
                            retryInterval: Duration, reachRetryWindow: Duration,
                            continuation: AsyncStream<TVConnectPhase>.Continuation) async {
        let clock = ContinuousClock()
        #if DEBUG
        let endpointLabel = "\(host):\(port)"
        let telemetryStarted = clock.now
        ADBTelemetry.record("adb.connector.start", fields: [
            "endpoint": endpointLabel,
            "authorize_timeout_ms": ADBTelemetry.durationMs(authorizeTimeout),
            "retry_interval_ms": ADBTelemetry.durationMs(retryInterval),
        ])
        #endif
        func yieldPhase(_ phase: TVConnectPhase) {
            #if DEBUG
            var fields: [String: Any] = [
                "endpoint": endpointLabel,
                "duration_ms": ADBTelemetry.durationMs(clock.now - telemetryStarted),
            ]
            switch phase {
            case .idle:
                fields["phase"] = "idle"
            case .probing:
                fields["phase"] = "probing"
            case .awaitingAuthorization(let elapsed):
                fields["phase"] = "awaiting_authorization"
                fields["elapsed_ms"] = ADBTelemetry.durationMs(elapsed)
            case .connected(let model):
                fields["phase"] = "connected"
                fields["model"] = ADBTelemetry.preview(model, maxChars: 120)
            case .failed(let kind, let message):
                fields["phase"] = "failed"
                fields["error_kind"] = kind.rawValue
                fields["error"] = ADBTelemetry.preview(message)
            }
            ADBTelemetry.record("adb.connector.phase", fields: fields)
            #endif
            continuation.yield(phase)
        }
        func finishCancelled() {
            #if DEBUG
            ADBTelemetry.record("adb.connector.phase", fields: [
                "endpoint": endpointLabel,
                "phase": "cancelled",
                "duration_ms": ADBTelemetry.durationMs(clock.now - telemetryStarted),
            ])
            #endif
            continuation.finish()
        }

        yieldPhase(.probing)
        let endpoint: ADBEndpoint
        do {
            endpoint = try ADBEndpoint(host: host, port: port)
        } catch let failure as ADBFailure {
            yieldPhase(.failed(kind: failure.kind, message: failure.message))
            continuation.finish()
            return
        } catch {
            yieldPhase(.failed(kind: .device, message: error.localizedDescription))
            continuation.finish()
            return
        }

        let started = clock.now
        while !Task.isCancelled {
            let attemptElapsed = clock.now - started
            let remaining = authorizeTimeout - attemptElapsed
            guard remaining > .zero else {
                yieldPhase(.failed(kind: .unauthorized,
                                   message: Self.authorizationTimeoutMessage(authorizeTimeout)))
                continuation.finish()
                return
            }
            let remainingSeconds = Self.seconds(of: remaining)
            // Keep ONE TCP connection open while the device shows its "Allow USB
            // debugging?" dialog (adbd holds the socket open until the user
            // accepts, and tearing down the socket every 4 s cancels the prompt).
            // The ticker starts only once the client has really offered its key,
            // i.e. the prompt is on screen. A host that is still connecting (TCP
            // timeout 5 s) or unreachable keeps showing `.probing`.
            let (keyOffered, keyOfferedSignal) = AsyncStream<Void>.makeStream(bufferingPolicy: .bufferingNewest(1))
            let ticker = Task {
                var signals = keyOffered.makeAsyncIterator()
                guard await signals.next() != nil else { return }
                do {
                    while !Task.isCancelled {
                        let waited = clock.now - started
                        guard waited < authorizeTimeout else { return }
                        yieldPhase(.awaitingAuthorization(elapsed: waited))
                        try await Task.sleep(for: .seconds(1))
                    }
                } catch {}
            }
            defer { keyOfferedSignal.finish() }
            do {
                let summary = try await ADBHandshakeObserver.$keyOffered.withValue({ keyOfferedSignal.yield(()) }) {
                    try await checker.summary(host: endpoint.host, port: endpoint.port,
                                              timeout: remainingSeconds)
                }
                ticker.cancel()
                guard !Task.isCancelled else {
                    finishCancelled()
                    return
                }
                let record = TVDeviceRecord(serial: summary.serial, model: summary.model,
                                            host: endpoint.host, port: endpoint.port,
                                            mac: summary.mac, lastSeen: Date())
                directory.remember(record)
                yieldPhase(.connected(summary.model))
                continuation.finish()
                return
            } catch let failure as ADBFailure {
                ticker.cancel()
                if Task.isCancelled {
                    finishCancelled()
                    return
                }
                if failure.kind == .unreachable {
                    let elapsed = clock.now - started
                    guard elapsed + retryInterval < min(reachRetryWindow, authorizeTimeout) else {
                        yieldPhase(.failed(kind: failure.kind, message: failure.message))
                        continuation.finish()
                        return
                    }
                    // Not reached yet: say so honestly (never "tap Allow") and retry.
                    yieldPhase(.probing)
                    do {
                        try await Task.sleep(for: retryInterval)
                    } catch {
                        finishCancelled()
                        return
                    }
                    continue
                }
                guard failure.kind == .unauthorized else {
                    yieldPhase(.failed(kind: failure.kind, message: failure.message))
                    continuation.finish()
                    return
                }
                let elapsed = clock.now - started
                guard elapsed < authorizeTimeout else {
                    yieldPhase(.failed(kind: .unauthorized,
                                       message: Self.authorizationTimeoutMessage(authorizeTimeout)))
                    continuation.finish()
                    return
                }
                yieldPhase(.awaitingAuthorization(elapsed: elapsed))
                let delay = min(retryInterval, authorizeTimeout - elapsed)
                if delay > .zero {
                    do {
                        try await Task.sleep(for: delay)
                    } catch {
                        finishCancelled()
                        return
                    }
                } else {
                    await Task.yield()
                }
            } catch {
                ticker.cancel()
                if Task.isCancelled {
                    finishCancelled()
                    return
                }
                yieldPhase(.failed(kind: .device, message: error.localizedDescription))
                continuation.finish()
                return
            }
        }
        finishCancelled()
    }

    private static func seconds(of duration: Duration) -> TimeInterval {
        Double(duration.components.seconds)
            + Double(duration.components.attoseconds) / 1_000_000_000_000_000_000
    }

    private static func authorizationTimeoutMessage(_ timeout: Duration) -> String {
        let seconds = Double(timeout.components.seconds)
            + Double(timeout.components.attoseconds) / 1_000_000_000_000_000_000
        let amount = seconds >= 1
            ? "\(Int(seconds.rounded())) seconds"
            : "\(Int((seconds * 1000).rounded())) milliseconds"
        return "No authorization after \(amount). On the TV open Settings > Developer options, "
            + "make sure USB debugging is on, then retry; if no prompt appears, "
            + "revoke USB debugging authorizations and reconnect."
    }
}
