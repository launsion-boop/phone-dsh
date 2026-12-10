// SPDX-License-Identifier: MIT
import Foundation
import Security

/// Strict fail-closed `URLSessionTaskDelegate` for all `open-device-v1` LAN HTTPS traffic
/// (`/mcp`, `/metalio/apps/upload`, `/ota/upload`, `/audio/stream`).
///
/// Security invariants (`spec/device/v1/open-device.md`, `lan-mcp.md`, `open-device-audio.md`):
/// - Minimum TLS 1.2 (`makeSessionConfiguration()`).
/// - Strict RFC 7469 SPKI SHA-256 leaf pin verification against `LANCertificatePinStore`.
/// - Exact `host == expectedEndpoint.host` & `port == expectedEndpoint.port` check when bound to an endpoint.
/// - Exact SAN `dNSName == H` (no wildcards, no Subject CN), validity period, and `serverAuth` EKU check.
/// - **NEVER** falls back to OS trust (`.useSystemTrust` is rejected fail-closed with `.tlsPinMismatch`).
/// - **NEVER** accepts non-ServerTrust authentication challenges.
/// - **NEVER** follows HTTP redirects (prevents Bearer token leakage across hosts).
public final class OpenDeviceStrictPinnedDelegate: NSObject, URLSessionTaskDelegate, @unchecked Sendable {
    public enum ChallengeOutcome: Equatable, Sendable {
        case acceptPinned(LANCertificatePin)
        case cancel(LANCertificatePinDiagnostic?)
    }

    private let expectedEndpoint: LANEndpoint?
    private let pinStore: LANCertificatePinStore
    private let evaluator: LANCertificatePinEvaluator
    private let lock = NSLock()
    private var _lastDiagnostic: LANCertificatePinDiagnostic?

    public var lastDiagnostic: LANCertificatePinDiagnostic? {
        lock.withLock { _lastDiagnostic }
    }

    /// Creates a strict fail-closed pinned delegate.
    /// - Parameters:
    ///   - expectedEndpoint: Optional single expected `(host, port)`. When provided, any challenge
    ///     for a different host or port fails closed immediately with `.tlsNameMismatch`.
    ///     When `nil` (e.g. a shared multi-device session such as LAN audio streaming), every
    ///     target `(host, port)` must still have an enrolled pin in `pinStore`.
    ///   - pinStore: SPKI pin store to validate against.
    ///   - now: Clock closure used for certificate validity checks (injectable for tests).
    public init(
        expectedEndpoint: LANEndpoint? = nil,
        pinStore: LANCertificatePinStore = .shared,
        now: @escaping @Sendable () -> Date = { Date() }
    ) {
        self.expectedEndpoint = expectedEndpoint
        self.pinStore = pinStore
        self.evaluator = LANCertificatePinEvaluator(store: pinStore, now: now)
        super.init()
    }

    /// Returns an ephemeral TLS 1.2+ `URLSessionConfiguration` with cookies, caching,
    /// credential storage, and connectivity waits disabled.
    public static func makeSessionConfiguration(
        requestTimeout: TimeInterval = 15,
        resourceTimeout: TimeInterval = 30
    ) -> URLSessionConfiguration {
        let cfg = LANCertificatePinSessionDelegate.makeSessionConfiguration()
        cfg.timeoutIntervalForRequest = requestTimeout
        cfg.timeoutIntervalForResource = resourceTimeout
        cfg.waitsForConnectivity = false
        // Cap concurrent TLS handshakes per embedded MCU (no-PSRAM ESP32-C3 uses ~30-40 KiB/handshake).
        cfg.httpMaximumConnectionsPerHost = 1
        return cfg
    }

    /// Pure fail-closed evaluation helper (also directly unit-testable without a live socket).
    public func evaluateChallenge(
        authenticationMethod: String,
        host: String,
        port: Int,
        leafCertificateDER: Data?
    ) -> ChallengeOutcome {
        guard authenticationMethod == NSURLAuthenticationMethodServerTrust else {
            return .cancel(nil)
        }
        let normalizedPort = port <= 0 ? 443 : port
        if let expectedEndpoint {
            guard host == expectedEndpoint.host, normalizedPort == expectedEndpoint.port else {
                return .cancel(.tlsNameMismatch)
            }
        }
        guard (1...65535).contains(normalizedPort),
              LANDeviceCandidate.hostname(host) == host else {
            return .cancel(.tlsHostnameInvalid)
        }
        guard pinStore.pins(forHost: host, port: normalizedPort) != nil else {
            return .cancel(.tlsPinMismatch)
        }
        guard let leafCertificateDER, !leafCertificateDER.isEmpty else {
            return .cancel(.tlsChainMissing)
        }
        switch evaluator.evaluate(leafCertificateDER: leafCertificateDER, host: host, port: normalizedPort) {
        case .acceptPinned(let pin):
            return .acceptPinned(pin)
        case .useSystemTrust:
            // Strict fail-closed: open-device-v1 NEVER falls back to OS trust.
            return .cancel(.tlsPinMismatch)
        case .reject(let diagnostic):
            return .cancel(diagnostic)
        }
    }

    public func urlSession(
        _ session: URLSession,
        didReceive challenge: URLAuthenticationChallenge,
        completionHandler: @escaping (URLSession.AuthChallengeDisposition, URLCredential?) -> Void
    ) {
        let space = challenge.protectionSpace
        let serverTrust = space.serverTrust
        let leafDER = serverTrust.flatMap { LANCertificatePinEvaluator.leafCertificateDER(from: $0) }
        let outcome = evaluateChallenge(
            authenticationMethod: space.authenticationMethod,
            host: space.host,
            port: space.port,
            leafCertificateDER: leafDER
        )
        switch outcome {
        case .acceptPinned:
            guard let serverTrust else {
                recordDiagnostic(.tlsChainMissing)
                completionHandler(.cancelAuthenticationChallenge, nil)
                return
            }
            recordDiagnostic(nil)
            completionHandler(.useCredential, URLCredential(trust: serverTrust))
        case .cancel(let diagnostic):
            recordDiagnostic(diagnostic)
            completionHandler(.cancelAuthenticationChallenge, nil)
        }
    }

    /// Task-level authentication challenge hook required for `URLSession.bytes(for:)` /
    /// `URLSession.bytes(for:delegate:)` (Apple's internal `AsyncBytes` task delegate proxy
    /// dispatches ONLY task-level `URLSessionTaskDelegate` challenges and never falls back to
    /// the session-level `URLSessionDelegate` method).
    public func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        didReceive challenge: URLAuthenticationChallenge,
        completionHandler: @escaping (URLSession.AuthChallengeDisposition, URLCredential?) -> Void
    ) {
        urlSession(session, didReceive: challenge, completionHandler: completionHandler)
    }

    /// Strict fail-closed: never follow HTTP redirects so Bearer tokens cannot leak.
    public func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest,
        completionHandler: @escaping (URLRequest?) -> Void
    ) {
        completionHandler(nil)
    }

    private func recordDiagnostic(_ diagnostic: LANCertificatePinDiagnostic?) {
        lock.withLock { _lastDiagnostic = diagnostic }
    }
}
