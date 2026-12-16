// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — PhoneDSHGateway: upstream transport.
//
// One long-lived `URLSession` carries external model/tool requests; a second
// local-only session carries loopback upstreams with fast-fail timeouts. The
// delegate object below turns URLSession callbacks into an ordered event stream
// so the gateway can make retry decisions before it writes the first downstream
// byte, while still forwarding SSE/chunked bodies as they arrive. The attempt
// object is intentionally not an `AsyncSequence` consumer of the downstream
// stream: a downstream cancellation only sets a flag, it never cancels the
// URLSession task, so the full upstream response is still received and recorded.

import Foundation
import PhoneDSHAgentCore

// MARK: - Host allow-list

/// One entry of `ModelGatewayConfiguration.allowedUpstreamHosts`.
///
/// Entry syntax: a bare host (optionally followed by `:port`), or the same
/// host with an explicit scheme. A bare host accepts any port; an explicit port
/// and an explicit scheme, when given, must match.
///
/// Two wildcard forms exist for Apps that admit more than a fixed list: `*`
/// admits every host (`https://*` every HTTPS host), and `*.corp.example`
/// admits `corp.example` together with every host below it. The wildcard only
/// widens the host check; the `CredentialProvider` still decides per host
/// whether a credential is attached, so `*` never leaks the model key.
struct GatewayHostRule: Equatable, Sendable {
    var scheme: String?
    var host: String
    var port: Int?

    init?(rawValue: String) {
        var text = rawValue.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard !text.isEmpty else { return nil }
        if let separator = text.range(of: "://") {
            let scheme = String(text[..<separator.lowerBound])
            guard scheme == "http" || scheme == "https" else { return nil }
            self.scheme = scheme
            text = String(text[separator.upperBound...])
        } else {
            self.scheme = nil
        }
        if let slash = text.firstIndex(of: "/") {
            text = String(text[..<slash])
        }
        var port: Int?
        if let colon = text.lastIndex(of: ":"), text[text.index(after: colon)...].allSatisfy(\.isNumber) {
            let suffix = String(text[text.index(after: colon)...])
            guard let parsed = Int(suffix), parsed > 0, parsed <= 65535 else { return nil }
            port = parsed
            text = String(text[..<colon])
        }
        guard !text.isEmpty else { return nil }
        self.host = text
        self.port = port
    }

    func matches(_ url: URL) -> Bool {
        guard let scheme = url.scheme?.lowercased(), scheme == "http" || scheme == "https" else {
            return false
        }
        if let required = self.scheme, required != scheme { return false }
        guard let candidate = url.host?.lowercased(),
              Self.hostMatches(candidate, pattern: host) else { return false }
        if let required = port {
            // URLComponents omits the scheme's default port from a serialized
            // URL, so compare the effective port instead of only the explicit
            // one. An explicit `:443` rule must admit `https://host/path`.
            let effective = url.port ?? (scheme == "https" ? 443 : 80)
            guard effective == required else { return false }
        }
        return true
    }

    /// `*` admits every host; `*.corp.example` admits `corp.example` and every
    /// host below it; anything else is an exact, case-insensitive match.
    static func hostMatches(_ candidate: String, pattern: String) -> Bool {
        if pattern == "*" { return true }
        if pattern.hasPrefix("*.") {
            let suffix = String(pattern.dropFirst(2))
            guard !suffix.isEmpty else { return false }
            return candidate == suffix || candidate.hasSuffix("." + suffix)
        }
        return candidate == pattern
    }

    /// True for `*` and `*.suffix` rules, which admit more than one host.
    var isWildcard: Bool { host == "*" || host.hasPrefix("*.") }

    /// Best-effort URL used to open a connection in `prewarm()`. A wildcard
    /// rule names no connectable host and is skipped.
    func prewarmURL() -> URL? {
        guard !isWildcard else { return nil }
        let loopbackHosts: Set<String> = ["127.0.0.1", "localhost", "::1"]
        let scheme = self.scheme ?? (loopbackHosts.contains(host) ? "http" : "https")
        var components = URLComponents()
        components.scheme = scheme
        components.host = host
        components.port = port
        components.path = "/"
        return components.url
    }
}

// MARK: - URLSession callbacks

enum UpstreamAttemptEvent: Sendable {
    case response(status: Int, headers: [String: String])
    case data(Data)
    /// The URLSession task completed; `error` is non-nil for a transport error
    /// (including a truncated body) and carries the underlying URLSession error
    /// so the gateway can preserve its domain and code (G2-FIX-32).
    case finished(error: Error?)
}

/// One in-flight URLSession data task and its ordered event stream.
final class UpstreamAttempt: @unchecked Sendable {
    let events: AsyncStream<UpstreamAttemptEvent>
    private let continuation: AsyncStream<UpstreamAttemptEvent>.Continuation
    private let lock = NSLock()
    private var task: URLSessionDataTask?
    private var reusedConnection: Bool?
    private var didFinish = false
    /// Bot egress writes are per-host approvals; a redirect would send the
    /// same body to a host the user did not approve. The caller receives the
    /// 3xx and must issue a new, separately approved request instead.
    private var refusesRedirects = false

    init() {
        var captured: AsyncStream<UpstreamAttemptEvent>.Continuation!
        self.events = AsyncStream<UpstreamAttemptEvent> { continuation in
            captured = continuation
        }
        self.continuation = captured
    }

    func attach(_ task: URLSessionDataTask) {
        lock.lock()
        self.task = task
        lock.unlock()
    }

    /// Cancels the upstream task. Only used when the gateway itself abandons an
    /// attempt to retry; a downstream cancellation never calls this.
    func cancel() {
        lock.lock()
        let task = self.task
        lock.unlock()
        task?.cancel()
    }

    func receive(response status: Int, headers: [String: String]) {
        continuation.yield(.response(status: status, headers: headers))
    }

    func receive(data: Data) {
        continuation.yield(.data(data))
    }

    func complete(error: Error?) {
        lock.lock()
        guard !didFinish else {
            lock.unlock()
            return
        }
        didFinish = true
        lock.unlock()
        continuation.yield(.finished(error: error))
        continuation.finish()
    }

    func recordConnectionReuse(_ reused: Bool) {
        lock.lock()
        reusedConnection = reused
        lock.unlock()
    }

    func setRefusesRedirects(_ value: Bool) {
        lock.lock()
        refusesRedirects = value
        lock.unlock()
    }

    var refusesRedirectsNow: Bool {
        lock.lock()
        defer { lock.unlock() }
        return refusesRedirects
    }

    var connectionReused: Bool? {
        lock.lock()
        defer { lock.unlock() }
        return reusedConnection
    }
}

/// The origin and normalized path a host credential was attached for. A
/// redirect may reuse that credential only when the new URL has the same
/// effective scope; otherwise the gateway returns the 3xx to the caller.
private struct GatewayCredentialRedirectScope: Equatable, Sendable {
    let scheme: String
    let host: String
    let effectivePort: Int
    let path: String

    init?(_ url: URL) {
        guard let scheme = url.scheme?.lowercased(),
              scheme == "http" || scheme == "https",
              let host = url.host?.lowercased(), !host.isEmpty else { return nil }
        self.scheme = scheme
        self.host = host
        self.effectivePort = url.port ?? (scheme == "https" ? 443 : 80)
        self.path = ModelGatewayCredentialRouting.normalizedPath(url)
    }
}

/// The host credential attached to one in-flight task and the exact scope it
/// was resolved for. URLSession can build the redirect `newRequest` without the
/// `Authorization` header, so the delegate re-applies this credential after it
/// has verified the target is still inside the same scope.
private struct GatewayCredentialRedirect: Sendable {
    let scope: GatewayCredentialRedirectScope
    let credential: Credential
}

/// One upstream attempt's timing record. Host-only by construction: the path
/// and query never enter this struct.
private struct GatewayUpstreamTiming {
    let host: String
    let startedAt: TimeInterval
    var firstByteAt: TimeInterval?
    var status: Int?
}

/// URLSession delegate shared by every gateway request. URLSession retains the
/// delegate, so the session must be invalidated in `ModelGateway.shutdown()`.
final class GatewaySessionCoordinator: NSObject, URLSessionDataDelegate, URLSessionTaskDelegate,
    @unchecked Sendable {
    private let rules: [GatewayHostRule]
    private let egressAuthorizer: (any EgressHostAuthorizing)?
    private let refusesOfficialWebRedirects: Bool
    private let diagnostics: GatewayUpstreamDiagnostics
    /// Injected so a resume regression can observe that the old session was
    /// actually invalidated instead of only dereferenced.
    private let sessionInvalidator: @Sendable (URLSession) -> Void
    private let lock = NSLock()
    private var attempts: [ObjectIdentifier: UpstreamAttempt] = [:]
    private var credentialRedirects: [ObjectIdentifier: GatewayCredentialRedirect] = [:]
    private var timings: [ObjectIdentifier: GatewayUpstreamTiming] = [:]
    private var sessionStorage: URLSession?
    private var localSessionStorage: URLSession?
    private var toolSessionStorage: URLSession?
    private var lastReuse: Bool?
    private var shutDown = false
    let delegateQueue: OperationQueue

    init(allowedHosts: [GatewayHostRule],
         egressAuthorizer: (any EgressHostAuthorizing)? = nil,
         refusesOfficialWebRedirects: Bool = false,
         diagnostics: GatewayUpstreamDiagnostics = .standardError,
         sessionInvalidator: @escaping @Sendable (URLSession) -> Void = {
             $0.invalidateAndCancel()
         }) {
        self.rules = allowedHosts
        self.egressAuthorizer = egressAuthorizer
        self.refusesOfficialWebRedirects = refusesOfficialWebRedirects
        self.diagnostics = diagnostics
        self.sessionInvalidator = sessionInvalidator
        let queue = OperationQueue()
        queue.name = "phone-dsh.phone-gateway.session"
        // W7 keeps this serial on purpose: URLSession delivers didReceive
        // callbacks for one task on the delegate queue, so concurrent
        // operations could reorder a response body. The per-request work is
        // only a yield into an AsyncStream; the disk write is batched below,
        // so the serial queue is not the streaming bottleneck.
        queue.maxConcurrentOperationCount = 1
        queue.qualityOfService = .userInitiated
        self.delegateQueue = queue
        super.init()
    }

    func makeSession(timeout: TimeInterval) -> URLSession {
        let session = buildSession(timeout: timeout)
        let localSession = buildLocalSession(timeout: timeout)
        let toolSession = buildToolSession(timeout: timeout)
        lock.lock()
        sessionStorage = session
        localSessionStorage = localSession
        toolSessionStorage = toolSession
        lock.unlock()
        return session
    }

    /// Swaps all URLSessions without entering the gateway's shutdown state.
    ///
    /// The new sessions are built before the lock is taken, so a concurrent
    /// `begin` sees exactly the old set or exactly the new set. The old
    /// sessions are invalidated after the swap: a request already on the wire
    /// is cancelled (park drained/cancelled them), while every new request
    /// uses the fresh, prewarmed pool.
    @discardableResult
    func replaceSession(timeout: TimeInterval) -> URLSession? {
        lock.lock()
        guard !shutDown else {
            lock.unlock()
            return nil
        }
        let old = sessionStorage
        let oldLocal = localSessionStorage
        let oldTool = toolSessionStorage
        let session = buildSession(timeout: timeout)
        let localSession = buildLocalSession(timeout: timeout)
        let toolSession = buildToolSession(timeout: timeout)
        sessionStorage = session
        localSessionStorage = localSession
        toolSessionStorage = toolSession
        lock.unlock()
        if let old, old !== session {
            sessionInvalidator(old)
        }
        if let oldLocal, oldLocal !== localSession {
            sessionInvalidator(oldLocal)
        }
        if let oldTool, oldTool !== toolSession {
            sessionInvalidator(oldTool)
        }
        return session
    }

    private func buildSession(timeout: TimeInterval) -> URLSession {
        let configuration = URLSessionConfiguration.ephemeral
        // A model request that finds the radio down waits for connectivity
        // instead of failing the turn; the caller can still cancel the stream.
        configuration.waitsForConnectivity = true
        // HTTP/2 is negotiated by URLSession (ALPN) and kept alive for the
        // lifetime of this single session; parallel tool/model calls need more
        // than the default per-host connection cap.
        configuration.httpMaximumConnectionsPerHost = 8
        configuration.httpShouldSetCookies = false
        configuration.urlCache = nil
        configuration.timeoutIntervalForRequest = timeout
        configuration.timeoutIntervalForResource = max(600, timeout)
        configuration.requestCachePolicy = .reloadIgnoringLocalCacheData
        return URLSession(configuration: configuration, delegate: self, delegateQueue: delegateQueue)
    }

    /// The local-upstream pool. A loopback port the App stopped listening on
    /// is a dead endpoint, not "the radio is down": `waitsForConnectivity`
    /// would hide the refusal and hold the Worker's `host.start()`/resume for
    /// `timeoutIntervalForResource` (600 s). Keep the resource window long for
    /// a streaming body, but fail a closed/failed connection immediately and
    /// bound the request (idle) timeout to 30 s.
    private func buildLocalSession(timeout: TimeInterval) -> URLSession {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.waitsForConnectivity = false
        configuration.httpMaximumConnectionsPerHost = 8
        configuration.httpShouldSetCookies = false
        configuration.urlCache = nil
        configuration.timeoutIntervalForRequest = min(max(1, timeout), 30)
        configuration.timeoutIntervalForResource = max(600, timeout)
        configuration.requestCachePolicy = .reloadIgnoringLocalCacheData
        return URLSession(configuration: configuration, delegate: self, delegateQueue: delegateQueue)
    }

    /// Non-model external tool egress pool (e.g. `bash curl` / `web_fetch` to
    /// arbitrary public hosts). Blocked or unreachable hosts must fail fast
    /// instead of lingering in `waitsForConnectivity` for 600 s and leaking
    /// inflight `/v1/http` connections after the Worker tool already timed out.
    private func buildToolSession(timeout: TimeInterval) -> URLSession {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.waitsForConnectivity = false
        configuration.httpMaximumConnectionsPerHost = 8
        configuration.httpShouldSetCookies = false
        configuration.urlCache = nil
        configuration.timeoutIntervalForRequest = min(max(1, timeout), 25)
        configuration.timeoutIntervalForResource = min(max(1, timeout), 60)
        configuration.requestCachePolicy = .reloadIgnoringLocalCacheData
        return URLSession(configuration: configuration, delegate: self, delegateQueue: delegateQueue)
    }

    /// `127.0.0.1`, `::1` and `localhost` are the App's own listeners. URL
    /// serialization may keep the IPv6 brackets, so both spellings match.
    static func isLoopbackHost(_ host: String?) -> Bool {
        switch host?.lowercased() {
        case "127.0.0.1", "localhost", "::1", "[::1]": return true
        default: return false
        }
    }

    func session() -> URLSession? {
        lock.lock()
        defer { lock.unlock() }
        return sessionStorage
    }

    func localSession() -> URLSession? {
        lock.lock()
        defer { lock.unlock() }
        return localSessionStorage
    }

    func toolSession() -> URLSession? {
        lock.lock()
        defer { lock.unlock() }
        return toolSessionStorage
    }

    /// The session a request to `url` will use.
    func session(for url: URL, waitsForConnectivity: Bool = true) -> URLSession? {
        lock.lock()
        defer { lock.unlock() }
        if Self.isLoopbackHost(url.host) { return localSessionStorage }
        return waitsForConnectivity ? sessionStorage : toolSessionStorage
    }

    func invalidate() {
        lock.lock()
        let session = sessionStorage
        let localSession = localSessionStorage
        let toolSession = toolSessionStorage
        sessionStorage = nil
        localSessionStorage = nil
        toolSessionStorage = nil
        shutDown = true
        lock.unlock()
        if let session { sessionInvalidator(session) }
        if let localSession { sessionInvalidator(localSession) }
        if let toolSession { sessionInvalidator(toolSession) }
    }

    var isShutDown: Bool {
        lock.lock()
        defer { lock.unlock() }
        return shutDown
    }

    func begin(_ request: URLRequest,
               carriesHostCredential: Bool = false,
               credential: Credential? = nil,
               refuseRedirects: Bool = false,
               waitsForConnectivity: Bool = true) -> UpstreamAttempt {
        let attempt = UpstreamAttempt()
        if refuseRedirects { attempt.setRefusesRedirects(true) }
        // Hold the lock across session lookup and task creation so a resume
        // session swap cannot invalidate the session between the two.
        lock.lock()
        let selected: URLSession?
        if Self.isLoopbackHost(request.url?.host) {
            selected = localSessionStorage
        } else if waitsForConnectivity {
            selected = sessionStorage
        } else {
            selected = toolSessionStorage
        }
        guard let session = selected else {
            lock.unlock()
            attempt.complete(error: URLError(.cannotConnectToHost))
            return attempt
        }
        let task = session.dataTask(with: request)
        let key = ObjectIdentifier(task)
        attempt.attach(task)
        attempts[key] = attempt
        timings[key] = GatewayUpstreamTiming(
            host: request.url?.host ?? "unknown",
            startedAt: diagnostics.now())
        if carriesHostCredential, let url = request.url,
           let scope = GatewayCredentialRedirectScope(url),
           let credential {
            credentialRedirects[key] = GatewayCredentialRedirect(
                scope: scope,
                credential: credential)
        }
        lock.unlock()
        task.resume()
        return attempt
    }

    func isAllowed(_ url: URL) -> Bool {
        if rules.contains(where: { $0.matches(url) }) { return true }
        // gateway-security.md §5 (PC-20261216-private-lan-egress): private-LAN
        // literals are admitted without an entry; loopback and public are not.
        if let scheme = url.scheme?.lowercased(), scheme == "http" || scheme == "https",
           let host = url.host, PrivateNetworkAddress.isPrivateLANLiteral(host) {
            return true
        }
        return egressAuthorizer?.allowsEgressHost(url) ?? false
    }

    var lastConnectionReuse: Bool? {
        lock.lock()
        defer { lock.unlock() }
        return lastReuse
    }

    // MARK: Delegate

    func urlSession(_ session: URLSession,
                    dataTask: URLSessionDataTask,
                    didReceive response: URLResponse,
                    completionHandler: @escaping (URLSession.ResponseDisposition) -> Void) {
        guard let http = response as? HTTPURLResponse else {
            completionHandler(.cancel)
            return
        }
        // A nil attempt is a `prewarm()` HEAD: allow it to complete so the
        // connection stays in the pool.
        guard let attempt = attempt(for: dataTask) else {
            completionHandler(.allow)
            return
        }
        var headers: [String: String] = [:]
        for (name, value) in http.allHeaderFields {
            headers[String(describing: name).lowercased()] = String(describing: value)
        }
        recordFirstByte(for: dataTask, status: http.statusCode)
        attempt.receive(response: http.statusCode, headers: headers)
        completionHandler(.allow)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        recordFirstByte(for: dataTask, status: nil)
        attempt(for: dataTask)?.receive(data: data)
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        let attempt = removeAttempt(for: task)
        let timing = removeTiming(for: task)
        if let timing {
            let now = diagnostics.now()
            diagnostics.recordCompletion(
                host: timing.host,
                elapsedMilliseconds: max(0, (now - timing.startedAt) * 1_000),
                firstByteMilliseconds: timing.firstByteAt.map { max(0, ($0 - timing.startedAt) * 1_000) },
                status: timing.status,
                error: error)
        }
        attempt?.complete(error: error)
    }

    /// Fires before URLSession gives up on a dead radio/connection path. Only
    /// the host is logged: the path and query stay out of the diagnostic.
    func urlSession(_ session: URLSession,
                    taskIsWaitingForConnectivity task: URLSessionTask) {
        let host = task.currentRequest?.url?.host
            ?? task.originalRequest?.url?.host
            ?? "unknown"
        diagnostics.recordWaitingForConnectivity(host: host)
    }

    func urlSession(_ session: URLSession,
                    task: URLSessionTask,
                    didFinishCollecting metrics: URLSessionTaskMetrics) {
        let reused = metrics.transactionMetrics.contains { $0.isReusedConnection }
        lock.lock()
        lastReuse = reused
        lock.unlock()
        attempt(for: task)?.recordConnectionReuse(reused)
    }

    func urlSession(_ session: URLSession,
                    task: URLSessionTask,
                    willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest,
                    completionHandler: @escaping (URLRequest?) -> Void) {
        if refusesOfficialWebRedirects, let original = task.originalRequest?.url,
           OfficialDeepSeekWebRoute.admits(method: task.originalRequest?.httpMethod ?? "", url: original) {
            completionHandler(nil)
            return
        }
        // A Bot egress write was approved for one method and host. Following
        // a redirect would send the same body to a destination the user did
        // not approve, and the approval layer cannot be awaited from this
        // synchronous delegate. Hand the 3xx back; the caller may re-issue the
        // write and it will be approved on its own.
        if attempt(for: task)?.refusesRedirectsNow == true {
            completionHandler(nil)
            return
        }
        // Never follow a redirect outside the allow-list. A request carrying a
        // host credential may only follow a redirect whose scheme, host, port
        // and normalized path remain the same credential scope; URLSession
        // otherwise reuses headers such as `x-api-key` for the new URL. Return
        // nil to hand the 3xx response to the caller instead of forwarding the
        // credential to a same-host MCP path or another allow-listed host.
        guard let url = request.url, isAllowed(url) else {
            completionHandler(nil)
            return
        }
        if let original = credentialRedirect(for: task) {
            guard let target = GatewayCredentialRedirectScope(url),
                  target == original.scope else {
                completionHandler(nil)
                return
            }
            // URLSession builds `newRequest` from the redirect response and can
            // omit the host-managed `Authorization` header. The target is
            // already verified to be the exact same scope, so re-apply the
            // credential the gateway resolved for it instead of relying on
            // URLSession's header copy. The Worker never sees this value.
            var redirected = request
            original.credential.apply(to: &redirected)
            completionHandler(redirected)
            return
        }
        completionHandler(request)
    }

    /// Whether a redirect stays inside the exact credential scope the gateway
    /// already authenticated. Queries are not part of the credential scope;
    /// trailing separators are normalized so `/mcp` and `/mcp/` compare equal.
    static func sameCredentialScope(_ lhs: URL, _ rhs: URL) -> Bool {
        guard let leftScheme = lhs.scheme?.lowercased(),
              let rightScheme = rhs.scheme?.lowercased(),
              leftScheme == "http" || leftScheme == "https",
              rightScheme == leftScheme,
              let leftHost = lhs.host?.lowercased(),
              let rightHost = rhs.host?.lowercased(),
              !leftHost.isEmpty,
              leftHost == rightHost else { return false }
        let leftPort = lhs.port ?? (leftScheme == "https" ? 443 : 80)
        let rightPort = rhs.port ?? (rightScheme == "https" ? 443 : 80)
        guard leftPort == rightPort else { return false }
        return ModelGatewayCredentialRouting.normalizedPath(lhs)
            == ModelGatewayCredentialRouting.normalizedPath(rhs)
    }

    private func recordFirstByte(for task: URLSessionTask, status: Int?) {
        let now = diagnostics.now()
        lock.lock()
        guard var timing = timings[ObjectIdentifier(task)] else {
            lock.unlock()
            return
        }
        if timing.firstByteAt == nil { timing.firstByteAt = now }
        if let status { timing.status = status }
        timings[ObjectIdentifier(task)] = timing
        lock.unlock()
    }

    private func removeTiming(for task: URLSessionTask) -> GatewayUpstreamTiming? {
        lock.lock()
        defer { lock.unlock() }
        return timings.removeValue(forKey: ObjectIdentifier(task))
    }

    private func attempt(for task: URLSessionTask) -> UpstreamAttempt? {
        lock.lock()
        defer { lock.unlock() }
        return attempts[ObjectIdentifier(task)]
    }

    private func credentialRedirect(for task: URLSessionTask) -> GatewayCredentialRedirect? {
        lock.lock()
        defer { lock.unlock() }
        return credentialRedirects[ObjectIdentifier(task)]
    }

    private func removeAttempt(for task: URLSessionTask) -> UpstreamAttempt? {
        lock.lock()
        defer { lock.unlock() }
        credentialRedirects.removeValue(forKey: ObjectIdentifier(task))
        return attempts.removeValue(forKey: ObjectIdentifier(task))
    }
}

// MARK: - Metrics, replay window and downstream bridge

/// Thread-safe counters behind `ModelGateway.metrics()`.
final class GatewayMetricsStore: @unchecked Sendable {
    private let lock = NSLock()
    private var inFlight = 0
    private var bytesUp = 0
    private var bytesDown = 0
    private var retries = 0
    private var replayHits = 0
    private var workerCredentialsDropped = 0
    private var resumeHits = 0
    private var resumeBytes = 0
    private var resumeMisses = 0

    func beginRequest() {
        lock.lock()
        inFlight += 1
        lock.unlock()
    }

    func endRequest() {
        lock.lock()
        inFlight = max(0, inFlight - 1)
        lock.unlock()
    }

    func addRequestBytes(_ count: Int) {
        lock.lock()
        bytesUp += count
        lock.unlock()
    }

    func addResponseBytes(_ count: Int) {
        lock.lock()
        bytesDown += count
        lock.unlock()
    }

    func recordRetry() {
        lock.lock()
        retries += 1
        lock.unlock()
    }

    func recordReplayHit() {
        lock.lock()
        replayHits += 1
        lock.unlock()
    }

    func recordDroppedWorkerCredential() {
        lock.lock()
        workerCredentialsDropped += 1
        lock.unlock()
    }

    func recordResumeHit(bytes: Int) {
        lock.lock()
        resumeHits += 1
        resumeBytes += max(0, bytes)
        lock.unlock()
    }

    func recordResumeMiss() {
        lock.lock()
        resumeMisses += 1
        lock.unlock()
    }

    func snapshot(connectionReused: Bool?) -> ModelGatewayMetrics {
        lock.lock()
        defer { lock.unlock() }
        return ModelGatewayMetrics(inFlight: inFlight,
                                   bytesUp: bytesUp,
                                   bytesDown: bytesDown,
                                   retries: retries,
                                   replayHits: replayHits,
                                   connectionReused: connectionReused,
                                   workerCredentialsDropped: workerCredentialsDropped,
                                   resumeHits: resumeHits,
                                   resumeBytes: resumeBytes,
                                   resumeMisses: resumeMisses)
    }
}

/// The host-controlled replay window. The controller opens it while the host
/// state machine is Recovering, so retried model calls are served from the
/// response log instead of the upstream.
final class GatewayReplayWindow: @unchecked Sendable {
    private let lock = NSLock()
    private var open = false

    var isOpen: Bool {
        lock.lock()
        defer { lock.unlock() }
        return open
    }

    func set(open: Bool) {
        lock.lock()
        self.open = open
        lock.unlock()
    }
}

/// One downstream consumer. Termination is observed but never forwarded to
/// the upstream: the pump keeps reading so the response can be recorded.
final class GatewayDownstream: @unchecked Sendable {
    private let continuation: AsyncThrowingStream<GatewayResponseChunk, Error>.Continuation
    private let lock = NSLock()
    private var cancelled = false
    private var terminated = false
    private var finished = false
    private var nextCancellationToken: UInt64 = 1
    private var cancellationHandlers: [(token: UInt64, handler: @Sendable () -> Void)] = []

    init(_ continuation: AsyncThrowingStream<GatewayResponseChunk, Error>.Continuation) {
        self.continuation = continuation
    }

    var isCancelled: Bool {
        lock.lock()
        defer { lock.unlock() }
        return cancelled
    }

    func observe(_ termination: AsyncThrowingStream<GatewayResponseChunk, Error>.Continuation.Termination) {
        lock.lock()
        var handlers: [@Sendable () -> Void] = []
        if case .cancelled = termination {
            cancelled = true
            handlers = cancellationHandlers.map(\.handler)
        }
        cancellationHandlers.removeAll()
        terminated = true
        lock.unlock()
        for handler in handlers { handler() }
    }

    /// Runs `handler` when the consumer cancels the stream. An already
    /// cancelled downstream invokes it immediately; a normally finished one
    /// never does. Returns a token callers can pass to
    /// ``removeCancellationHandler(_:)`` once the guarded operation completes.
    @discardableResult
    func onCancellation(_ handler: @escaping @Sendable () -> Void) -> UInt64? {
        lock.lock()
        if cancelled {
            lock.unlock()
            handler()
            return nil
        }
        guard !terminated, !finished else {
            lock.unlock()
            return nil
        }
        let token = nextCancellationToken
        nextCancellationToken &+= 1
        cancellationHandlers.append((token: token, handler: handler))
        lock.unlock()
        return token
    }

    func removeCancellationHandler(_ token: UInt64?) {
        guard let token else { return }
        lock.lock()
        cancellationHandlers.removeAll { $0.token == token }
        lock.unlock()
    }

    func yield(_ chunk: GatewayResponseChunk) {
        lock.lock()
        let canWrite = !terminated && !finished
        lock.unlock()
        if canWrite {
            continuation.yield(chunk)
        }
    }

    func finish(throwing error: Error? = nil) {
        lock.lock()
        guard !terminated, !finished else {
            lock.unlock()
            return
        }
        finished = true
        cancellationHandlers.removeAll()
        lock.unlock()
        if let error {
            continuation.finish(throwing: error)
        } else {
            continuation.finish()
        }
    }
}
