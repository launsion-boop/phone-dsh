// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — PhoneDSHGateway: model gateway.
//
// PLAN §2.1/§2.5. The gateway is the App-process HTTP client for model
// upstreams: it forwards request and SSE response bytes, keeps a bounded
// content-addressed response log for replay while the host recovers, injects
// credentials so the Worker never sees a key, and applies the Backoff state's
// 429/5xx/transport retry policy. It does not implement a model. Model bodies
// are forwarded unchanged; only host-managed MCP response bodies are rewritten
// to remove the credentials the host injected (see SensitiveResponseBody).
//
// The module depends on PhoneDSHAgentCore only. The loopback origin lives in
// PhoneDSHLoopback (which depends on this direction would be a cycle),
// so the request/response value types are defined here and `GatewayEgressAdapter`
// exposes the closure shape the facade maps onto `HTTPEgress`.

import Foundation
import PhoneDSHAgentCore

// MARK: - Configuration

/// Backoff policy for upstream 429, 5xx and transport failures (PLAN §2.5).
public struct ModelGatewayBackoffPolicy: Equatable, Sendable {
    /// Delay before the first retry, in seconds.
    public var initialDelay: TimeInterval
    /// Multiplier applied after each failed attempt.
    public var multiplier: Double
    /// Upper bound of one delay, in seconds.
    public var maximumDelay: TimeInterval
    /// Fraction of the delay randomized into `[delay·(1−jitter), delay]`.
    public var jitterFraction: Double
    /// Total attempts including the first one.
    ///
    /// The W1-GATEWAY spec says "at most 5 attempts", so the default five means
    /// four retries (delays 1, 2, 4 and 8 s), not five retries.
    public var maximumAttempts: Int

    public init(initialDelay: TimeInterval = 1,
                multiplier: Double = 2,
                maximumDelay: TimeInterval = 60,
                jitterFraction: Double = 0.2,
                maximumAttempts: Int = 5) {
        self.initialDelay = max(0, initialDelay)
        self.multiplier = max(1, multiplier)
        self.maximumDelay = max(0, maximumDelay)
        self.jitterFraction = min(max(0, jitterFraction), 1)
        self.maximumAttempts = max(1, maximumAttempts)
    }

    /// Delay before the retry that follows attempt `retry` (1-based).
    ///
    /// A `Retry-After` hint wins over the exponential schedule and is clamped
    /// to `maximumDelay`; otherwise the delay is exponential with optional
    /// downward jitter.
    public func delay(forRetry retry: Int, retryAfter: TimeInterval?) -> TimeInterval {
        if let retryAfter {
            return min(maximumDelay, max(0, retryAfter))
        }
        let exponent = Double(max(0, retry - 1))
        let exponential = initialDelay * pow(multiplier, exponent)
        let capped = min(maximumDelay, exponential)
        guard jitterFraction > 0 else { return capped }
        return capped * Double.random(in: (1 - jitterFraction)...1)
    }
}

enum OfficialDeepSeekWebRoute {
    private static let paths: Set<String> = ["/v1/tools/search", "/v1/tools/fetch"]

    static func matchesScope(_ url: URL) -> Bool {
        url.scheme?.lowercased() == "https" && url.host?.lowercased() == "api.deepseek.com"
            && (url.port ?? 443) == 443
            && paths.contains(ModelGatewayCredentialRouting.normalizedPath(url))
    }

    static func admits(method: String, url: URL) -> Bool {
        method == "POST" && paths.contains { url.absoluteString == "https://api.deepseek.com" + $0 }
    }
}

/// Model gateway configuration.
public struct ModelGatewayConfiguration: Equatable, Sendable {
    /// Response log cap of PLAN §2.3.
    public static let defaultResponseLogQuotaBytes = 128 * 1024 * 1024

    /// Upstream hosts the gateway may connect to; empty denies every host.
    ///
    /// Entries are a bare host (optionally followed by `:port`) or the same
    /// host with an explicit scheme. A bare host accepts any port.
    public var allowedUpstreamHosts: Set<String>
    /// Exact model endpoint URLs explicitly approved for POST retries. A
    /// match requires the same scheme, host, effective port and path; query
    /// parameters do not affect the classification. Empty disables POST
    /// retries, including for requests to ``allowedUpstreamHosts``.
    public var replaySafeModelEndpoints: Set<String>
    /// Configured model provider base URLs whose model-protocol write routes
    /// (Messages, Files API upload/delete, `count_tokens`, Responses,
    /// completions — matching `ModelProviderEndpointPaths` and Android
    /// `LoopbackModelProxy`) belong to the host's model edge rather than
    /// ordinary Bot tool egress. Adding a base here does NOT widen automatic
    /// 429/5xx POST retries (``replaySafeModelEndpoints`` stays separate) and
    /// does NOT exempt unrelated paths on the same host.
    public var modelProtocolBaseURLs: Set<String>
    /// Bounded response log size; least recently used entries are evicted.
    public var responseLogQuotaBytes: Int
    /// Request headers that participate in the response-log key.
    public var responseLogHeaderNames: Set<String>
    /// 429/5xx/transport backoff policy.
    public var backoff: ModelGatewayBackoffPolicy
    /// Timeout of one upstream attempt, in seconds.
    public var upstreamRequestTimeout: TimeInterval
    /// How long a resumed request waits for the original recording to commit.
    ///
    /// The Worker asks to resume a response body at a byte offset after its
    /// downstream consumer stopped pulling (a suspended WebKit page, a broken
    /// stream hop). The gateway may still be recording the upstream body, so a
    /// resume waits up to this interval for the response-log commit before it
    /// fails the request. It never re-contacts the upstream. A constant rather
    /// than a stored field keeps ``ModelGatewayConfiguration``'s layout stable
    /// for the already-compiled host modules. A recording that is still
    /// streaming after this interval is treated as not recoverable (the stall
    /// self-test's upstream never completes).
    public static let defaultResumeWaitSeconds: TimeInterval = 4

    public init(allowedUpstreamHosts: Set<String> = [],
                replaySafeModelEndpoints: Set<String> = [],
                modelProtocolBaseURLs: Set<String> = [],
                responseLogQuotaBytes: Int = ModelGatewayConfiguration.defaultResponseLogQuotaBytes,
                responseLogHeaderNames: Set<String> = ["accept", "content-type"],
                backoff: ModelGatewayBackoffPolicy = ModelGatewayBackoffPolicy(),
                upstreamRequestTimeout: TimeInterval = 60) {
        self.allowedUpstreamHosts = allowedUpstreamHosts
        self.replaySafeModelEndpoints = replaySafeModelEndpoints
        self.modelProtocolBaseURLs = modelProtocolBaseURLs
        self.responseLogQuotaBytes = max(0, responseLogQuotaBytes)
        self.responseLogHeaderNames = Set(responseLogHeaderNames.map { $0.lowercased() })
        self.backoff = backoff
        self.upstreamRequestTimeout = max(1, upstreamRequestTimeout)
    }

    /// The model endpoints a Worker posts to under one provider base URL:
    /// `<base>/v1/messages`, `<base>/messages`, `<base>/v1/chat/completions`
    /// and `<base>/chat/completions`. Hosts pass the result as
    /// ``replaySafeModelEndpoints`` so model POSTs keep the gateway's 429/5xx
    /// backoff (and `Retry-After`) while ordinary egress POSTs stay single-shot.
    /// The base's query and fragment are dropped; an unusable base yields `[]`.
    public static func standardModelEndpoints(baseURL: URL) -> Set<String> {
        guard var components = URLComponents(url: baseURL, resolvingAgainstBaseURL: false),
              let scheme = components.scheme?.lowercased(), scheme == "https" || scheme == "http",
              components.host?.isEmpty == false else { return [] }
        components.query = nil
        components.fragment = nil
        components.user = nil
        components.password = nil
        var basePath = components.path
        while basePath.hasSuffix("/") { basePath.removeLast() }
        var endpoints: Set<String> = []
        for suffix in ["/v1/messages", "/messages", "/v1/chat/completions", "/chat/completions"] {
            components.path = basePath + suffix
            if let url = components.url { endpoints.insert(url.absoluteString) }
        }
        return endpoints
    }

    /// The one allow-list the gateway enforces (ENG-04): the model upstream
    /// hosts plus the hosts the App/scenario explicitly admits for Worker
    /// `/v1/http` egress (`scenario.json` `network.allow`).
    ///
    /// The union is the contract; callers never pass only one of the two to
    /// the gateway. An empty result denies every host.
    public static func effectiveAllowedUpstreamHosts(modelHosts: Set<String>,
                                                     egressAllowHosts: Set<String>) -> Set<String> {
        modelHosts.union(egressAllowHosts)
            .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
            .filter { !$0.isEmpty }
            .reduce(into: Set<String>()) { $0.insert($1) }
    }
}

// MARK: - Request, response and errors

/// One model/tool request forwarded by the host (`/v1/http` egress,
/// spec/exec-bridge-v1 §6). `method` and `url` are the upstream target; the
/// gateway drops every `Authorization`/`Proxy-Authorization`/`X-PDSH-*` header
/// before injecting the credential from the `CredentialProvider`.
///
/// Spec/exec-bridge-v1 §6 relays a harness-supplied upstream `Authorization`
/// as `X-PDSH-Upstream-Authorization`. PLAN's security decision makes the host
/// credential authoritative, so that relay is dropped too;
/// `ModelGatewayMetrics.workerCredentialsDropped` exposes how often it
/// happened instead of discarding it silently.
public struct GatewayRequest: Equatable, Sendable {
    /// Worker → host: resume a previously delivered response body at this
    /// byte offset. The gateway serves the suffix from its response log and
    /// never re-contacts the upstream.
    public static let resumeFromHeader = "x-pdsh-resume-from"
    /// Host → Worker: marks a response served from the response log because of
    /// ``resumeFromHeader``.
    public static let resumedHeader = "x-pdsh-resumed"
    /// Worker → host: the trusted MCP client's per-start egress credential
    /// (`PDSH_MCP_EGRESS_TOKEN`). The host requires it on every exact MCP route
    /// before resolving a credential, and the existing `x-pdsh-*` strip keeps
    /// it out of the upstream request (spec/bot/v1/mcp-endpoint.md §1.1).
    public static let mcpEgressHeader = "x-pdsh-mcp-egress"

    public var method: String
    public var url: URL
    public var headers: [String: String]
    public var body: Data

    public init(method: String, url: URL, headers: [String: String] = [:], body: Data = Data()) {
        self.method = method
        self.url = url
        self.headers = headers
        self.body = body
    }
}

/// Host-side gate over the exact MCP routes of one `EgressHostAuthorizing`
/// instance.
///
/// The same object decides both which URLs are exact MCP routes (the predicate
/// that authorises credential injection) and whether a request carries the
/// current host-run `PDSH_MCP_EGRESS_TOKEN`. Keeping one owner prevents a gate
/// that protects only some of the routes the credential router serves
/// (spec/bot/v1/mcp-endpoint.md §1.1).
public protocol MCPEgressGating: EgressHostAuthorizing {
    /// Installs the host-run credential. The value lives in host memory only.
    func setMCPEgressToken(_ token: String)

    /// Returns `true` when `url` is outside every exact MCP route, or when the
    /// request header value matches the installed credential. Missing/empty
    /// values never match.
    func admitsMCPEgress(to url: URL, headers: [String: String]) -> Bool
}

/// One network write the host is about to send through `/v1/http`.
///
/// `method` is the upper-cased upstream method; `url` is the parsed target.
/// The approval layer uses only the method and the lower-cased host; the path,
/// query and fragment never participate in the Grant key.
public struct BotEgressWriteRequest: Equatable, Sendable {
    public var method: String
    public var url: URL
    /// Whether the target is inside the gateway's allow-list. The approval
    /// layer uses it to let the ordinary `host_not_allowed` answer through for
    /// non-Task writes; a Task's missing `task.network-write` is still denied
    /// first with its named cause.
    public var hostAllowed: Bool

    public init(method: String, url: URL, hostAllowed: Bool = true) {
        self.method = method
        self.url = url
        self.hostAllowed = hostAllowed
    }

    /// Operation name of the Grant this write needs, for example `egress.post`.
    public var operation: String { "egress.\(method.lowercased())" }
    /// Host-only Grant resource. Scheme, port, path and query are excluded so
    /// one approval covers a host's writes on the approved method.
    public var resource: String {
        let host = url.host?.lowercased().trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        return "host=\(host)"
    }
}

/// The outcome of the Bot egress approval layer.
public enum BotEgressWriteDecision: Equatable, Sendable {
    /// The write is a Bot write and the user authorized it (now or earlier).
    case allow
    /// The write is not attributable to a Bot session; keep the ordinary
    /// allow-list behaviour (workbench unchanged).
    case notBot
    /// The write must not leave the host. `code` is the stable lower-snake
    /// cause the `/v1/http` failure envelope carries.
    case deny(code: String, message: String)
}

/// Host-composition seam that decides Bot network writes at the `/v1/http`
/// exit (spec/v1/gateway-security.md §5, spec/bot/v1/README.md §2.4).
///
/// The gateway calls this only for POST/PUT/PATCH/DELETE, before enforcing the
/// allow-list and before credential resolution, response logging, redirect
/// following or any socket. The request carries the allow-list decision so the
/// Bot runtime can distinguish a Task subset denial (which must be the first,
/// named answer) from ordinary not-allowed workbench traffic. An implementation
/// that has no Bot runtime returns ``BotEgressWriteDecision/notBot``.
public protocol BotEgressWriteApproving: Sendable {
    func approveBotEgressWrite(_ request: BotEgressWriteRequest) async -> BotEgressWriteDecision
}

/// One downstream response chunk. The first chunk carries `status` and the
/// response headers; later chunks carry body bytes only; the last chunk has
/// `isFinal` set. The loopback layer maps this 1:1 to its `HTTPEgressChunk`.
public struct GatewayResponseChunk: Equatable, Sendable {
    public var status: Int?
    public var headers: [String: String]
    public var body: Data
    public var isFinal: Bool

    public init(status: Int? = nil, headers: [String: String] = [:], body: Data = Data(),
                isFinal: Bool = false) {
        self.status = status
        self.headers = headers
        self.body = body
        self.isFinal = isFinal
    }
}

/// Gateway failures. Messages carry a host name or a short reason only; the
/// credential, request headers and request body never appear here.
public enum ModelGatewayError: Error, Equatable, Sendable {
    case hostNotAllowed(String)
    case invalidRequest(String)
    case credentialUnavailable
    case upstreamFailed(String)
    case shuttingDown
    /// The upstream transport failed after the retry budget. The URLSession
    /// error domain and code are preserved so the failure is diagnosable from
    /// the `/v1/http` response and the run log instead of a generic
    /// "transport failure" string (G2-FIX-32).
    case transportFailure(reason: String, underlyingDomain: String, underlyingCode: Int)
    /// A model-side caller needs a 2xx and treats the upstream status as the
    /// failure cause (the retry budget is already exhausted). `/v1/http` maps
    /// it to the `upstream_status` class of the egress taxonomy (ENG-04);
    /// plain tool egress never uses this case because it forwards the upstream
    /// response unchanged.
    case upstreamStatus(status: Int, host: String)
    /// The target is an exact MCP route but the request did not carry the
    /// current `PDSH_MCP_EGRESS_TOKEN`. Answered before any credential is
    /// resolved or injected, before a socket is opened and before a
    /// response-log entry is written (spec/bot/v1/mcp-endpoint.md §1.1).
    case mcpEgressForbidden
    /// A Bot session's network write was denied, cancelled or timed out at the
    /// Bot egress approval layer, or a Task session lacks
    /// `task.network-write`. `code` is the specific stable cause
    /// (`egress_approval_denied`, `bot_egress_ambiguous`,
    /// `bot_egress_unattributed`, `task_network_write_denied`); the loopback
    /// class stays one `egress_approval_denied` 403. Answered before
    /// credential resolution, any socket and any response-log entry.
    case egressApprovalDenied(code: String, message: String)
}

extension ModelGatewayError: LocalizedError {
    public var errorDescription: String? {
        switch self {
        case .hostNotAllowed(let host):
            return "upstream host is not allowed: \(host)"
        case .invalidRequest(let reason):
            return "invalid gateway request: \(reason)"
        case .credentialUnavailable:
            return "no credential is configured for the upstream host"
        case .upstreamFailed(let reason):
            return "upstream request failed: \(reason)"
        case .shuttingDown:
            return "model gateway is shutting down"
        case .transportFailure(let reason, let domain, let code):
            return "upstream transport failed: \(reason) (\(domain) \(code))"
        case .upstreamStatus(let status, let host):
            return "upstream \(host) answered HTTP \(status)"
        case .mcpEgressForbidden:
            return "the MCP egress credential is missing or invalid"
        case .egressApprovalDenied(_, let reason):
            return reason.isEmpty
                ? "the Bot did not approve this network write"
                : "the Bot did not approve this network write: \(reason)"
        }
    }
}

extension ModelGatewayError {
    /// Stable lower-snake cause code. This is the value the loopback
    /// `/v1/http` layer copies into the response `error.code` and the
    /// `X-PDSH-Proxy-Error` header, and into the run-log diagnostic.
    public var structuredErrorCode: String {
        switch self {
        case .hostNotAllowed:
            return "host_not_allowed"
        case .invalidRequest:
            return "invalid_request"
        case .credentialUnavailable:
            return "credential_unavailable"
        case .upstreamFailed:
            return "upstream_failed"
        case .shuttingDown:
            return "shutting_down"
        case .transportFailure:
            return "transport_failure"
        case .upstreamStatus:
            return "upstream_status"
        case .mcpEgressForbidden:
            return "mcp_egress_forbidden"
        case .egressApprovalDenied(let code, _):
            return code.isEmpty ? "egress_approval_denied" : code
        }
    }

    /// HTTP status the loopback `/v1/http` layer writes when this failure
    /// happens before a response head (spec/exec-bridge-v1 §6): 403 for a
    /// disallowed origin, 502 for a proxy-side failure.
    public var proxyStatusCode: Int {
        switch self {
        case .hostNotAllowed, .mcpEgressForbidden, .egressApprovalDenied:
            return 403
        case .invalidRequest:
            return 400
        case .credentialUnavailable, .upstreamFailed, .shuttingDown,
             .transportFailure, .upstreamStatus:
            return 502
        }
    }

    /// Value of the `X-PDSH-Proxy-Error` header for `proxyStatusCode`. An
    /// egress-approval denial keeps its specific stable cause; only the
    /// loopback `xl_error.code` class is the generic `egress_approval_denied`.
    public var proxyErrorCode: String {
        switch self {
        case .hostNotAllowed:
            return "forbidden"
        case .invalidRequest:
            return "bad_request"
        case .credentialUnavailable:
            return "credential_unavailable"
        case .upstreamFailed, .transportFailure, .upstreamStatus:
            return "upstream"
        case .shuttingDown:
            return "shutting_down"
        case .mcpEgressForbidden:
            return "mcp_egress_forbidden"
        case .egressApprovalDenied(let code, _):
            return code.isEmpty ? "egress_approval_denied" : code
        }
    }
}

/// Cross-module bridge to the loopback `/v1/http` writer.
///
/// `PhoneDSHGateway` cannot import `PhoneDSHLoopback` (the
/// dependency direction of PLAN §2.1) and the loopback writer only receives
/// `any Error` from the egress stream. Foundation's standard NSError
/// `userInfo` keys are therefore the contract between the two modules:
/// ``ModelGatewayError/structuredErrorCode`` travels in
/// `NSLocalizedFailureReasonErrorKey` and a transport cause in
/// `NSUnderlyingErrorKey`. The loopback failure envelope reads exactly those
/// keys (`HTTPEgressFailure(error:)`).
extension ModelGatewayError: CustomNSError {
    public static var errorDomain: String { "PhoneDSHGateway.ModelGatewayError" }

    /// One distinct code per case; 0 is never used.
    public var errorCode: Int {
        switch self {
        case .hostNotAllowed: return 1
        case .invalidRequest: return 2
        case .credentialUnavailable: return 3
        case .upstreamFailed: return 4
        case .shuttingDown: return 5
        case .transportFailure: return 6
        case .upstreamStatus: return 7
        case .mcpEgressForbidden: return 8
        case .egressApprovalDenied: return 9
        }
    }

    public var errorUserInfo: [String: Any] {
        var info: [String: Any] = [
            NSLocalizedDescriptionKey: errorDescription ?? structuredErrorCode,
            NSLocalizedFailureReasonErrorKey: structuredErrorCode,
        ]
        if case .transportFailure(let reason, let domain, let code) = self {
            info[NSUnderlyingErrorKey] = NSError(
                domain: domain,
                code: code,
                userInfo: [NSLocalizedDescriptionKey: reason])
        }
        return info
    }
}

// MARK: - Clock

/// Clock injection point for retry backoff tests.
public protocol GatewayClock: Sendable {
    /// Current wall-clock time, used to resolve an HTTP-date `Retry-After`.
    var now: Date { get }
    /// Suspends for `seconds`; throwing cancels the retry loop.
    func sleep(for seconds: TimeInterval) async throws
}

/// Wall clock used in production.
public struct SystemGatewayClock: GatewayClock {
    public init() {}

    public var now: Date { Date() }

    public func sleep(for seconds: TimeInterval) async throws {
        guard seconds > 0 else { return }
        try await Task.sleep(nanoseconds: UInt64(min(seconds, 3600) * 1_000_000_000))
    }
}

// MARK: - Metrics

/// Counters exposed by `ModelGateway.metrics()`.
public struct ModelGatewayMetrics: Equatable, Sendable {
    /// Requests accepted and not yet fully received.
    public var inFlight: Int
    /// Request body bytes handed to URLSession, across attempts.
    public var bytesUp: Int
    /// Response body bytes received from upstream, across attempts.
    public var bytesDown: Int
    /// Retries scheduled.
    public var retries: Int
    /// Responses answered from the response log.
    public var replayHits: Int
    /// Reuse flag of the most recent `URLSessionTaskMetrics`, when collected.
    public var connectionReused: Bool?
    /// Requests that carried a Worker `Authorization`,
    /// `Proxy-Authorization` or `X-PDSH-Upstream-Authorization` header which the
    /// gateway discarded before injecting the host credential (PLAN §2.5).
    public var workerCredentialsDropped: Int
    /// Resume requests served from the committed response log.
    public var resumeHits: Int
    /// Response body bytes re-delivered by those resumes.
    public var resumeBytes: Int
    /// Resume requests whose recording was not committed before the wait
    /// interval elapsed.
    public var resumeMisses: Int

    public init(inFlight: Int = 0,
                bytesUp: Int = 0,
                bytesDown: Int = 0,
                retries: Int = 0,
                replayHits: Int = 0,
                connectionReused: Bool? = nil,
                workerCredentialsDropped: Int = 0,
                resumeHits: Int = 0,
                resumeBytes: Int = 0,
                resumeMisses: Int = 0) {
        self.inFlight = inFlight
        self.bytesUp = bytesUp
        self.bytesDown = bytesDown
        self.retries = retries
        self.replayHits = replayHits
        self.connectionReused = connectionReused
        self.workerCredentialsDropped = workerCredentialsDropped
        self.resumeHits = resumeHits
        self.resumeBytes = resumeBytes
        self.resumeMisses = resumeMisses
    }
}

// MARK: - Gateway

/// App-process model gateway (PLAN §2.5).
///
/// One actor owns one long-lived `URLSession`. The public `handle` entry point
/// is nonisolated: it starts a pump task and returns a response stream, so a
/// caller may bridge it onto the loopback `HTTPEgress` protocol without an
/// actor hop in the hot path.
public actor ModelGateway {
    public nonisolated let configuration: ModelGatewayConfiguration

    private nonisolated let credentialProvider: any CredentialProvider
    private nonisolated let officialDeepSeekWebCredentialProvider: (any CredentialProvider)?
    private nonisolated let egressAuthorizer: (any EgressHostAuthorizing)?
    /// Bot network-write approval at the `/v1/http` exit. `nil` keeps the
    /// matrix's ordinary allow-list behaviour for every deployment without a
    /// Bot runtime (workbench, tests, native MCP).
    private nonisolated let botEgressApprover: (any BotEgressWriteApproving)?
    /// P26 §2.10 model-purpose execution point (PC-20261113). `nil` provider
    /// means no deployment-specific purpose source is installed, so every
    /// exchange takes the frozen absent branch (one `purpose_absent`
    /// diagnostic, no behaviour change). It never denies for absence.
    private nonisolated let modelPurpose: ModelPurposeExecutionPoint
    private nonisolated let upstreamDiagnostics: GatewayUpstreamDiagnostics
    /// The `purpose_absent` diagnostic is a gateway-wide fact, recorded once
    /// instead of once per egress request.
    private nonisolated let purposeAbsentOnce = GatewayOnceFlag()
    /// spec/v1/tono-account.md §5: which origins get the 401/503 inspection.
    private nonisolated let cloudResponsePolicy: TonoCloudResponsePolicy
    /// spec/v1/tono-account.md §11/§13.9: told about each cloud-origin billing
    /// answer (402 or 429 `concurrency_limit`).
    private nonisolated let cloudCreditsHandler: (@Sendable (TonoCloudResponsePolicy.BillingNotice) -> Void)?
    private nonisolated let responseLog: (any ResponseLogging)?
    private nonisolated let responseOutcomeHandler: (@Sendable (GatewayResponseReceipt) -> Void)?
    private nonisolated let clock: any GatewayClock
    private nonisolated let hostRules: [GatewayHostRule]
    private nonisolated let coordinator: GatewaySessionCoordinator
    private nonisolated let metricsStore = GatewayMetricsStore()
    private nonisolated let replayWindow = GatewayReplayWindow()

    private var prewarmTasks: [URLSessionTask] = []
    private var isShutdown = false

    /// Creates the gateway.
    ///
    /// - Parameters:
    ///   - configuration: Upstream allow-list, response-log and retry policy.
    ///   - credentialProvider: Host-side credential source.
    ///   - responseLog: Optional bounded response log.
    ///   - responseOutcomeHandler: Optional bounded terminal-outcome callback
    ///     (committed/replayed/resumed). It receives only the response key,
    ///     status, body size and disposition, never the body or credentials.
    ///   - clock: Retry/backoff clock.
    ///   - egressAuthorizer: Exact-URL MCP grant. An implementation that also
    ///     conforms to ``MCPEgressGating`` supplies the host-run egress
    ///     credential and gates every exact route it admits.
    ///   - botEgressApprover: Bot network-write approval seam. The App installs
    ///     the same live policy object it uses as `egressAuthorizer`; a
    ///     deployment without a Bot runtime leaves this `nil`.
    ///   - modelPurposeProvider: Purpose evidence for the P26 §2.10 execution
    ///     point. There is no wire carrier, so a purpose can only come from
    ///     host composition; a deployment without a per-request purpose source
    ///     leaves this `nil` and takes the frozen absent branch (one
    ///     `purpose_absent` diagnostic, no behaviour change).
    ///   - officialDeepSeekWebCredentialProvider: Optional official web route.
    ///   - cloudResponsePolicy: The origins whose 401 `credential_expired` /
    ///     503 `identity_unavailable` answers are re-sent
    ///     (spec/v1/tono-account.md §5). Production keeps the default.
    ///   - cloudCreditsHandler: Called once per cloud-origin billing answer —
    ///     the §11 credits conditions of a 402 and the §13.9 429
    ///     `concurrency_limit` — with its notice. The answer itself is
    ///     forwarded unchanged and never re-sent for a billing answer.
    public init(configuration: ModelGatewayConfiguration,
                credentialProvider: any CredentialProvider,
                responseLog: (any ResponseLogging)? = nil,
                responseOutcomeHandler: (@Sendable (GatewayResponseReceipt) -> Void)? = nil,
                clock: any GatewayClock = SystemGatewayClock(),
                egressAuthorizer: (any EgressHostAuthorizing)? = nil,
                botEgressApprover: (any BotEgressWriteApproving)? = nil,
                modelPurposeProvider: (any ModelPurposeProviding)? = nil,
                officialDeepSeekWebCredentialProvider: (any CredentialProvider)? = nil,
                upstreamDiagnostics: GatewayUpstreamDiagnostics = .standardError,
                cloudResponsePolicy: TonoCloudResponsePolicy = .production,
                cloudCreditsHandler: (@Sendable (TonoCloudResponsePolicy.BillingNotice) -> Void)? = nil) {
        self.configuration = configuration
        self.cloudResponsePolicy = cloudResponsePolicy
        self.cloudCreditsHandler = cloudCreditsHandler
        self.credentialProvider = credentialProvider
        self.officialDeepSeekWebCredentialProvider = officialDeepSeekWebCredentialProvider
        self.responseLog = responseLog
        self.responseOutcomeHandler = responseOutcomeHandler
        self.clock = clock
        self.egressAuthorizer = egressAuthorizer
        self.botEgressApprover = botEgressApprover
        self.modelPurpose = ModelPurposeExecutionPoint(provider: modelPurposeProvider)
        self.upstreamDiagnostics = upstreamDiagnostics
        let rules = configuration.allowedUpstreamHosts.compactMap(GatewayHostRule.init(rawValue:))
        self.hostRules = rules
        let coordinator = GatewaySessionCoordinator(allowedHosts: rules,
                                                    egressAuthorizer: egressAuthorizer,
                                                    refusesOfficialWebRedirects: officialDeepSeekWebCredentialProvider != nil,
                                                    diagnostics: upstreamDiagnostics)
        self.coordinator = coordinator
        _ = coordinator.makeSession(timeout: configuration.upstreamRequestTimeout)
    }

    deinit {
        // Idempotent: shutdown() already did this on the normal path.
        coordinator.invalidate()
    }

    // MARK: - Replay window (owned by the host state machine)

    /// Opens or closes the replay window. The controller opens it while the
    /// host state machine is Recovering.
    public nonisolated func setReplayWindow(open: Bool) {
        replayWindow.set(open: open)
    }

    public nonisolated func openReplayWindow() {
        replayWindow.set(open: true)
    }

    public nonisolated func closeReplayWindow() {
        replayWindow.set(open: false)
    }

    public nonisolated func isReplayWindowOpen() -> Bool {
        replayWindow.isOpen
    }

    private nonisolated func emitResponseReceipt(_ receipt: GatewayResponseReceipt) {
        responseOutcomeHandler?(receipt)
    }

    // MARK: - Requests

    /// Streams one upstream response as bytes arrive.
    ///
    /// The stream may fail with `ModelGatewayError`; it never exposes a
    /// credential. Cancelling the consumer does not cancel the upstream task:
    /// the response is still received and committed to the response log.
    public nonisolated func handle(_ request: GatewayRequest) -> AsyncThrowingStream<GatewayResponseChunk, Error> {
        let replayOpen = replayWindow.isOpen
        metricsStore.beginRequest()
        return AsyncThrowingStream<GatewayResponseChunk, Error> { continuation in
            let downstream = GatewayDownstream(continuation)
            continuation.onTermination = { termination in
                downstream.observe(termination)
            }
            Task { [self] in
                await perform(request, replayOpen: replayOpen, downstream: downstream)
                metricsStore.endRequest()
            }
        }
    }

    /// Opens one connection per allow-listed host. Called by the facade when
    /// returning to the foreground so the first model call does not pay for
    /// the TCP/TLS setup.
    public func prewarm() {
        guard !isShutdown else { return }
        prewarmTasks.removeAll { $0.state == .completed || $0.state == .canceling }
        for rule in hostRules {
            guard let url = rule.prewarmURL() else { continue }
            guard let session = coordinator.session(for: url) else { continue }
            var request = URLRequest(url: url)
            request.httpMethod = "HEAD"
            request.timeoutInterval = min(configuration.upstreamRequestTimeout, 15)
            request.cachePolicy = .reloadIgnoringLocalCacheData
            let task = session.dataTask(with: request)
            prewarmTasks.append(task)
            task.resume()
        }
    }

    /// Replaces the one upstream URLSession before a park/resume boot.
    ///
    /// A parked Worker keeps the gateway and its URLSession alive. The HTTP/2
    /// connection pool can be stale after the process was suspended (`network`
    /// changes, a closed NAT mapping), and a request on that pool only fails
    /// after `timeoutIntervalForRequest`/`waitsForConnectivity` expires. The
    /// resume path hands the fresh boot a fresh pool and prewarms it. The
    /// gateway is not shut down, so request handling keeps its normal errors
    /// and replay window.
    ///
    /// In-flight work was already drained/cancelled before the park; the old
    /// session is invalidated with `invalidateAndCancel()` so the stale
    /// connection cannot survive in a retained pool. `finishTasksAndInvalidate`
    /// would leave exactly that pool alive for the duration of the stall.
    public func rebuildSessionForResume() {
        guard !isShutdown else { return }
        prewarmTasks.forEach { $0.cancel() }
        prewarmTasks.removeAll()
        coordinator.replaceSession(timeout: configuration.upstreamRequestTimeout)
        prewarm()
    }

    /// Internal observation point for the resume regression: the session a
    /// request made after this call would use.
    nonisolated func currentSessionForTesting() -> URLSession? {
        coordinator.session()
    }

    /// Internal observation point for the loopback fast-fail regression.
    nonisolated func currentLocalSessionForTesting() -> URLSession? {
        coordinator.localSession()
    }

    /// Internal observation point for the tool egress fast-fail regression.
    nonisolated func currentToolSessionForTesting() -> URLSession? {
        coordinator.toolSession()
    }

    /// Cancels in-flight work and invalidates the one URLSession. Idempotent.
    public func shutdown() {
        guard !isShutdown else { return }
        isShutdown = true
        prewarmTasks.forEach { $0.cancel() }
        prewarmTasks.removeAll()
        coordinator.invalidate()
    }

    /// Builds the workspace response log with the quota from `configuration`.
    /// The facade injects the result into `init(configuration:...)`.
    public nonisolated static func makeResponseLog(configuration: ModelGatewayConfiguration,
                                                   workspaceRoot: URL,
                                                   cacheRoot: URL? = nil) throws -> ResponseLog {
        try ResponseLog(root: workspaceRoot,
                        quotaBytes: configuration.responseLogQuotaBytes,
                        cacheRoot: cacheRoot)
    }

    /// Snapshot of the gateway counters.
    public nonisolated func metrics() -> ModelGatewayMetrics {
        metricsStore.snapshot(connectionReused: coordinator.lastConnectionReuse)
    }

    // MARK: - MCP egress gate

    /// Whether one request may proceed past the MCP egress gate.
    ///
    /// The exact-route predicate is the same `EgressHostAuthorizing` instance
    /// that decides credential injection, so a gate limited to the four Bot
    /// paths cannot drift from the routes the credential router serves. The
    /// header value is byte-exact and compared in length-independent constant
    /// time (spec/bot/v1/mcp-endpoint.md §1.1).
    nonisolated func mcpEgressAdmitted(_ request: GatewayRequest) -> Bool {
        guard let gate = egressAuthorizer as? any MCPEgressGating else { return true }
        return gate.admitsMCPEgress(to: request.url, headers: request.headers)
    }

    /// Standard HTTP methods accepted by the `/v1/http` egress proxy (`PC-20261204`).
    nonisolated static func isStandardEgressMethod(_ method: String) -> Bool {
        ["GET", "HEAD", "POST", "PUT", "PATCH", "DELETE"].contains(method.uppercased())
    }

    /// Methods the Bot egress approval layer classifies as network writes.
    /// GET and HEAD keep the matrix's ordinary allow-list behaviour.
    nonisolated static func isBotEgressWriteMethod(_ method: String) -> Bool {
        ["POST", "PUT", "PATCH", "DELETE"].contains(method.uppercased())
    }

    // MARK: - Pump

    private nonisolated func perform(_ request: GatewayRequest,
                                     replayOpen: Bool,
                                     downstream: GatewayDownstream) async {
        let method = request.method.trimmingCharacters(in: .whitespacesAndNewlines).uppercased()
        guard !method.isEmpty else {
            downstream.finish(throwing: ModelGatewayError.invalidRequest("empty method"))
            return
        }
        guard Self.isStandardEgressMethod(method) else {
            downstream.finish(throwing: ModelGatewayError.invalidRequest("unsupported HTTP method: \(method)"))
            return
        }
        if (method == "GET" || method == "HEAD"), !request.body.isEmpty {
            downstream.finish(throwing: ModelGatewayError.invalidRequest("\(method) request must not carry a body"))
            return
        }
        guard let url = request.url as URL?,
              let scheme = url.scheme?.lowercased(),
              scheme == "http" || scheme == "https",
              url.host != nil else {
            downstream.finish(throwing: ModelGatewayError.invalidRequest("upstream URL must be http(s)"))
            return
        }
        // The allow-list decision is computed before the Bot approval seam but
        // enforced after it: a Task session without `task.network-write` must
        // return its named denial even for a host outside the list. The Bot
        // runtime returns `notBot` for every other not-allowed host, so the
        // ordinary `host_not_allowed` answer (and no card) is preserved.
        let hostAllowed = coordinator.isAllowed(url)
        // Before the response log, the resume path and any credential
        // resolution: an exact MCP route without the current host credential
        // is refused with no side effect at all.
        guard mcpEgressAdmitted(request) else {
            downstream.finish(throwing: ModelGatewayError.mcpEgressForbidden)
            return
        }
        guard !coordinator.isShutDown else {
            downstream.finish(throwing: ModelGatewayError.shuttingDown)
            return
        }

        // The exact-MCP grant is a second authorizer, not ordinary tool
        // egress: the Bot MCP control routes (/approval, /identity/*, /mcp)
        // and user connectors have their own credential gate, and asking for
        // a network-write card for the approval request itself would recurse.
        // Capture the admission once per exchange.
        let admittedByMCPGrant = egressAuthorizer?.allowsEgressHost(url) ?? false

        // Model-purpose execution point (P26 §2.10, PC-20261113). Staged
        // semantics: purpose present -> the one frozen enforcer decides, and a
        // denial ends the exchange before the Bot approval seam, the
        // allow-list answer, the response log, any credential resolution and
        // any socket; purpose absent -> one host-internal `purpose_absent`
        // diagnostic and the exchange is byte-for-byte the baseline. It never
        // fails closed for absence and never invents a default purpose.
        //
        // Presence never skips the enforcer (even on an exact-MCP route). Only
        // the `.absent` diagnostic + one-shot latch is gated on `!admittedByMCPGrant`
        // so boot-time loopback Bot MCP handshakes on 127.0.0.1 do not log
        // `purpose_absent host=127.0.0.1` or consume the latch before a real
        // model request arrives.
        switch modelPurpose.decide(request) {
        case .absent:
            if !admittedByMCPGrant, purposeAbsentOnce.claim() {
                upstreamDiagnostics.recordPurposeAbsent(host: url.host ?? "")
            }
        case .allowed:
            break
        case .denied(let denial):
            downstream.finish(throwing: denial)
            return
        }

        // Bot egress write approval (spec/v1/gateway-security.md §5): only the
        // four network-write methods, never an exact MCP route, never a
        // configured model-inference / model-protocol endpoint (including
        // Files API upload/delete, `count_tokens`, Responses, completions) or
        // the configured official DeepSeek Search/Fetch route. The approval
        // runs before the allow-list enforcement, the response log, any
        // credential resolution, any redirect and any socket. A deployment
        // without the Bot seam leaves this branch off.
        let isConfiguredModelWrite = Self.isReplaySafeRequest(
            method: method, url: url,
            replaySafeModelEndpoints: configuration.replaySafeModelEndpoints)
            || Self.isModelProtocolRequest(
                method: method, url: url,
                modelProtocolBaseURLs: configuration.modelProtocolBaseURLs)
            || (officialDeepSeekWebCredentialProvider != nil
                && OfficialDeepSeekWebRoute.matchesScope(url)
                && OfficialDeepSeekWebRoute.admits(method: method, url: url))
        var refusesBotEgressRedirects = false
        if !admittedByMCPGrant,
           Self.isBotEgressWriteMethod(method),
           !isConfiguredModelWrite,
           let approver = botEgressApprover {
            let request = BotEgressWriteRequest(
                method: method, url: url, hostAllowed: hostAllowed)
            let approval = Task { await approver.approveBotEgressWrite(request) }
            // A Worker disconnect cancels the pending card; workerRestarted
            // and the durable expiry remain the other terminal paths.
            let approvalCancelToken = downstream.onCancellation { approval.cancel() }
            let decision = await approval.value
            downstream.removeCancellationHandler(approvalCancelToken)
            switch decision {
            case .allow:
                // The caller may have timed out while the user was deciding.
                // Do not turn a dead request into a real upstream write: the
                // durable egress card keeps its once Grant for the retry.
                guard !downstream.isCancelled else {
                    downstream.finish(throwing: ModelGatewayError.egressApprovalDenied(
                        code: "egress_approval_denied",
                        message: "已提交审批，批准后请重试；这次网络写入没有发出"))
                    return
                }
                refusesBotEgressRedirects = true
            case .notBot:
                break
            case .deny(let code, let message):
                downstream.finish(throwing: ModelGatewayError.egressApprovalDenied(
                    code: code, message: message))
                return
            }
        }
        guard hostAllowed else {
            #if DEBUG
            DebugTelemetryBridge.record("gateway.http.deny", fields: [
                "host": url.host ?? "",
                "method": method,
                "path": DebugTelemetryBridge.preview(url.path, maxChars: 120),
                "reason": "host_not_allowed",
                "is_model": isConfiguredModelWrite,
                "ok": false,
            ])
            #endif
            downstream.finish(throwing: ModelGatewayError.hostNotAllowed(url.host ?? ""))
            return
        }

        let webProvider = OfficialDeepSeekWebRoute.matchesScope(url)
            ? officialDeepSeekWebCredentialProvider : nil
        if webProvider != nil && !OfficialDeepSeekWebRoute.admits(method: method, url: url) {
            downstream.finish(throwing: ModelGatewayError.invalidRequest("invalid official web tool request"))
            return
        }

        let key = ResponseLog.cacheKey(method: method,
                                       url: url,
                                       headers: request.headers,
                                       body: request.body,
                                       headerAllowList: configuration.responseLogHeaderNames)

        switch Self.resumeOffset(request.headers) {
        case .valid(let offset):
            await serveResume(key: key, offset: offset, downstream: downstream)
            return
        case .invalid:
            // A resume header that cannot be parsed is never a fresh request:
            // re-contacting the upstream would bill a new response and hide a
            // malformed Worker retry.
            downstream.finish(throwing: ModelGatewayError.invalidRequest(
                "invalid \(GatewayRequest.resumeFromHeader) header"))
            return
        case .absent:
            break
        }

        if webProvider == nil, replayOpen, let log = responseLog, let replay = await log.replay(key: key) {
            metricsStore.recordReplayHit()
            emitResponseReceipt(GatewayResponseReceipt(key: key,
                                                       status: replay.status,
                                                       bodyBytes: replay.body.count,
                                                       disposition: .replayed))
            var headers = Self.filteredResponseHeaders(replay.headers)
            headers["x-pdsh-replayed"] = "1"
            downstream.yield(GatewayResponseChunk(status: replay.status,
                                                  headers: headers,
                                                  body: Data(),
                                                  isFinal: false))
            if !replay.body.isEmpty {
                downstream.yield(GatewayResponseChunk(body: replay.body, isFinal: false))
            }
            downstream.yield(GatewayResponseChunk(isFinal: true))
            downstream.finish()
            return
        }

        // The Worker's credential is never authoritative (PLAN §2.5): the host
        // provider injects it below. Count the discard so the
        // spec/exec-bridge-v1 §6 relay seam is observable, not silent.
        if Self.hasWorkerCredentialHeaders(request.headers) {
            metricsStore.recordDroppedWorkerCredential()
        }

        let requestID = UUID().uuidString
        #if DEBUG
        let debugStartedAt = Date()
        let debugShouldLog = !(admittedByMCPGrant && (url.host == "127.0.0.1" || url.host == "localhost"))
        var debugFirstByteAt: Date?
        var debugLastStatus: Int?
        var debugResponseBytes = 0
        #endif
        var attemptNumber = 0
        let maximumAttempts = max(1, configuration.backoff.maximumAttempts)
        let requestMayRetry = webProvider == nil && Self.isReplaySafeRequest(
            method: method, url: url, replaySafeModelEndpoints: configuration.replaySafeModelEndpoints)
        // spec/v1/tono-account.md §5: the cloud origin's own rejections are
        // re-sent outside the backoff budget, with their own small counters.
        let inspectsCloudAnswers = webProvider == nil && cloudResponsePolicy.applies(to: url)
        var credentialRetries = 0
        var identityRetries = 0
        var policyResend = false
        var resolvedForResend: Credential?

        while true {
            if policyResend {
                policyResend = false
            } else {
                attemptNumber += 1
            }
            let credential: Credential
            if let resolved = resolvedForResend {
                credential = resolved
                resolvedForResend = nil
            } else {
                do {
                    credential = try await (webProvider ?? credentialProvider).credential(
                        for: ModelGatewayCredentialRouting.scope(for: url))
                    if webProvider != nil && (credential.kind != .bearer || credential.value.isEmpty) {
                        downstream.finish(throwing: ModelGatewayError.credentialUnavailable)
                        return
                    }
                } catch {
                    downstream.finish(throwing: ModelGatewayError.credentialUnavailable)
                    return
                }
            }

            // MCP is a property of the call, not of the credential kind. A
            // scalar `.bearer`/`.apiKey` MCP credential leaks exactly like a
            // header map when the upstream echoes it, so every MCP response
            // (admitted by the exact-URL grant, or carrying the Worker's
            // host-managed placeholder) takes the same sensitive path. The
            // credential kind only decides which exact values are redacted.
            // A non-2xx body is replaced by a controlled status diagnostic,
            // while a 2xx JSON/SSE body is inspected and exact injected values
            // (including the credential part of a standard Authorization
            // scheme) are redacted; JSON structure and the JSON-RPC id are
            // preserved. This is intentionally not a full pass-through.
            //
            // The official Search/Fetch route is sensitive for the same
            // reason, but its diagnostic must name the web tool rather than
            // an MCP server: a 404 there means DeepSeek could not retrieve
            // usable page content, not that an MCP endpoint was missing.
            let sensitiveKind = Self.sensitiveResponseKind(
                webTool: webProvider != nil,
                request: request,
                credential: credential,
                admittedByMCPGrant: admittedByMCPGrant)
            let sensitive = sensitiveKind != nil
            // Sensitive responses and gateways without a response log are never
            // recorded for replay/resume. If the downstream consumer already
            // disconnected, do not open a new upstream socket or linger in-flight.
            let recordsResponse = !sensitive && responseLog != nil
            if !recordsResponse && downstream.isCancelled {
                downstream.finish()
                return
            }
            let redactedValues = Self.credentialSecretValues(credential)
            let upstreamRequest = makeURLRequest(request, method: method, url: url,
                                                 credential: credential, officialWeb: webProvider != nil)
            metricsStore.addRequestBytes(request.body.count)
            let carriesHostCredential = Self.credentialCarriesSecret(credential)
            let waitsForConnectivity = isConfiguredModelWrite
                || carriesHostCredential
                || admittedByMCPGrant
                || webProvider != nil
            let attempt = coordinator.begin(
                upstreamRequest,
                carriesHostCredential: carriesHostCredential,
                credential: carriesHostCredential ? credential : nil,
                refuseRedirects: refusesBotEgressRedirects,
                waitsForConnectivity: waitsForConnectivity)
            let attemptCancelToken: UInt64? = recordsResponse
                ? nil
                : downstream.onCancellation { attempt.cancel() }
            defer { downstream.removeCancellationHandler(attemptCancelToken) }

            var headReceived = false
            var headForwarded = false
            var logStarted = false
            // W7 (§13): buffer response-log writes so a chunk is forwarded
            // before the log's disk I/O; the bytes and their order are
            // unchanged and a partial stream is still discarded by `abort`.
            var logAccumulator = ResponseLogAccumulator()
            var attemptFailed = false
            var attemptFailure: Error?
            var retryDelay: TimeInterval?
            var shouldRetry = false
            var sensitiveMode: SensitiveResponseMode = .ordinary
            var sensitiveBuffer = Data()
            var events = attempt.events.makeAsyncIterator()
            var replayedEvents: [UpstreamAttemptEvent] = []

            if inspectsCloudAnswers {
                let inspection = await Self.inspectCloudAnswer(&events,
                                                               url: url,
                                                               policy: cloudResponsePolicy)
                // §11/§13.9: a billing answer is forwarded unchanged and never
                // re-sent; the host only learns that it happened.
                if let notice = inspection.billing {
                    cloudCreditsHandler?(notice)
                }
                switch inspection.decision {
                case .refreshRetry where carriesHostCredential
                    && credentialRetries < TonoCloudResponsePolicy.credentialRetryMax
                    && !downstream.isCancelled:
                    credentialRetries += 1
                    let scope = ModelGatewayCredentialRouting.scope(for: url)
                    await credentialProvider.invalidate(credential, for: scope)
                    if let fresh = try? await credentialProvider.credential(for: scope),
                       Self.credentialCarriesSecret(fresh),
                       Self.credentialSecretValues(fresh) != redactedValues {
                        attempt.cancel()
                        metricsStore.recordRetry()
                        resolvedForResend = fresh
                        policyResend = true
                        continue
                    }
                    // Same value, an API key or a failed refresh: the original
                    // 401 goes to the Worker unchanged.
                    replayedEvents = inspection.consumed
                case .retryAfter(let delay)
                    where identityRetries < TonoCloudResponsePolicy.identityRetryMax
                    && !downstream.isCancelled:
                    identityRetries += 1
                    attempt.cancel()
                    metricsStore.recordRetry()
                    guard await sleepBeforeRetry(delay, downstream: downstream) else {
                        return
                    }
                    policyResend = true
                    continue
                default:
                    replayedEvents = inspection.consumed
                }
            }

            attemptLoop: while true {
                let event: UpstreamAttemptEvent
                if !replayedEvents.isEmpty {
                    event = replayedEvents.removeFirst()
                } else if let next = await events.next() {
                    event = next
                } else {
                    break attemptLoop
                }
                switch event {
                case .response(let status, let headers):
                    guard !headReceived else { continue }
                    headReceived = true
                    if !downstream.isCancelled,
                       requestMayRetry,
                       Self.isRetryableStatus(status),
                       attemptNumber < maximumAttempts {
                        retryDelay = configuration.backoff.delay(
                            forRetry: attemptNumber,
                            retryAfter: Self.retryAfter(headers: headers, now: clock.now))
                        shouldRetry = true
                        attempt.cancel()
                        break attemptLoop
                    }
                    var responseHeaders = Self.filteredResponseHeaders(
                        headers, redacting: redactedValues)
                    if sensitive {
                        if SensitiveResponseBody.statusForbidsBody(status: status,
                                                                   method: method) {
                            sensitiveMode = .suppressed
                        } else if !(200...299).contains(status) {
                            // The status is the diagnostic; the upstream body
                            // is never forwarded for a host-managed row.
                            let diagnostic = SensitiveResponseBody.controlledDiagnostic(
                                status: status,
                                kind: sensitiveKind ?? .mcp)
                            sensitiveMode = .controlled(diagnostic)
                            responseHeaders["content-type"] = "application/json; charset=utf-8"
                        } else if SensitiveResponseBody.isEventStream(headers) {
                            sensitiveMode = .eventStream(
                                SensitiveSSESanitizer(secrets: redactedValues))
                        } else {
                            sensitiveMode = .buffered
                        }
                    }
                    if !downstream.isCancelled {
                        #if DEBUG
                        debugLastStatus = status
                        if debugFirstByteAt == nil { debugFirstByteAt = Date() }
                        #endif
                        downstream.yield(GatewayResponseChunk(status: status,
                                                              headers: responseHeaders,
                                                              body: Data(),
                                                              isFinal: false))
                        headForwarded = true
                    }
                    if !sensitive, let log = responseLog {
                        try? await log.begin(requestID: requestID,
                                             key: key,
                                             status: status,
                                             headers: responseHeaders)
                        logStarted = true
                    }
                case .data(let data):
                    metricsStore.addResponseBytes(data.count)
                    #if DEBUG
                    debugResponseBytes += data.count
                    #endif
                    if headForwarded, !downstream.isCancelled {
                        switch sensitiveMode {
                        case .ordinary:
                            downstream.yield(GatewayResponseChunk(body: data, isFinal: false))
                        case .eventStream(let sanitizer):
                            for event in sanitizer.consume(data) {
                                downstream.yield(GatewayResponseChunk(body: event,
                                                                      isFinal: false))
                            }
                            if sanitizer.overflowed {
                                // A single SSE event grew past the bound
                                // without a blank line. The head already said
                                // text/event-stream, so fail closed with a
                                // controlled SSE event and cancel the
                                // upstream instead of buffering forever.
                                if !downstream.isCancelled {
                                    downstream.yield(GatewayResponseChunk(
                                        body: SensitiveResponseBody
                                            .controlledEventStreamOversizeEvent(
                                                kind: sensitiveKind ?? .mcp),
                                        isFinal: false))
                                }
                                sensitiveMode = .suppressed
                                attempt.cancel()
                                break attemptLoop
                            }
                        case .buffered:
                            // The upstream is untrusted. A 2xx JSON/text body
                            // is only buffered up to a fixed bound; an
                            // oversized body fails closed and cancels the
                            // upstream task so neither the App nor the
                            // URLSession event queue keeps growing.
                            let remaining = SensitiveResponseBody.maximumBufferedBodyBytes
                                - sensitiveBuffer.count
                            guard data.count <= remaining else {
                                sensitiveBuffer.removeAll(keepingCapacity: false)
                                sensitiveMode = .controlled(
                                    SensitiveResponseBody.controlledOversizeDiagnostic(
                                        kind: sensitiveKind ?? .mcp))
                                attempt.cancel()
                                break attemptLoop
                            }
                            sensitiveBuffer.append(data)
                        case .controlled, .suppressed:
                            // The upstream body is the sensitive surface; it
                            // is discarded even when the connection completes.
                            break
                        }
                    }
                    // Record after forwarding so the caller's first byte never
                    // waits for the response log's disk I/O.
                    if !sensitive, logStarted, let log = responseLog,
                       let batch = logAccumulator.append(data) {
                        do {
                            try await log.append(ResponseLogEntry(requestID: requestID,
                                                                  sequence: batch.sequence,
                                                                  body: batch.body))
                        } catch {
                            // A failed append leaves the recording incomplete;
                            // `finish` below only commits a consistent body and
                            // reports whether the entry was retained.
                        }
                    }
                case .finished(let error):
                    if error != nil, sensitiveMode.discardsUpstreamBody {
                        // The controlled diagnostic/no-body decision was made
                        // from the head; a body transport error cannot leak or
                        // invalidate the sanitized response.
                        attemptFailed = false
                        attemptFailure = nil
                    } else {
                        attemptFailed = error != nil
                        attemptFailure = error
                    }
                    break attemptLoop
                }
            }

            if shouldRetry {
                metricsStore.recordRetry()
                guard await sleepBeforeRetry(retryDelay ?? 0, downstream: downstream) else {
                    return
                }
                continue
            }

            if logStarted, let log = responseLog {
                if attemptFailed {
                    await log.abort(requestID: requestID)
                } else {
                    if let batch = logAccumulator.flush() {
                        do {
                            try await log.append(ResponseLogEntry(requestID: requestID,
                                                                  sequence: batch.sequence,
                                                                  body: batch.body))
                        } catch {
                            // The incomplete recording is aborted by `finish`
                            // below only if it cannot be committed consistently.
                        }
                    }
                    do {
                        // One atomic call: the receipt is non-nil only when the
                        // commit is still retained after quota eviction. A
                        // separate `receipt(key:)` lookup would race a
                        // concurrent finish that evicts this entry and would
                        // then have to invent a "committed" outcome for a key
                        // that no longer exists.
                        if let committed = try await log.finish(requestID: requestID) {
                            emitResponseReceipt(GatewayResponseReceipt(
                                key: committed.key,
                                status: committed.status,
                                bodyBytes: committed.bodyBytes,
                                disposition: .committed))
                        }
                    } catch {
                        // The response still reaches the caller; the absent
                        // receipt is the loud, bounded signal that it was not
                        // durably committed for replay.
                    }
                }
            }

            if attemptFailed {
                // A transport error is retried only before anything was written
                // downstream; once the head or a body byte went out the caller
                // sees the failure and the response is not retried.
                if !headReceived, !downstream.isCancelled, requestMayRetry,
                   attemptNumber < maximumAttempts {
                    metricsStore.recordRetry()
                    let delay = configuration.backoff.delay(forRetry: attemptNumber, retryAfter: nil)
                    guard await sleepBeforeRetry(delay, downstream: downstream) else {
                        return
                    }
                    continue
                }
                #if DEBUG
                if debugShouldLog {
                    let durationMs = Int((Date().timeIntervalSince(debugStartedAt) * 1000.0).rounded())
                    let failure = Self.transportFailure(attemptFailure)
                    DebugTelemetryBridge.record("gateway.http.error", fields: [
                        "host": url.host ?? "",
                        "method": method,
                        "path": DebugTelemetryBridge.preview(url.path, maxChars: 120),
                        "is_model": isConfiguredModelWrite || requestMayRetry,
                        "is_mcp": admittedByMCPGrant,
                        "attempts": attemptNumber,
                        "duration_ms": durationMs,
                        "error": DebugTelemetryBridge.preview(failure.localizedDescription, maxChars: 180),
                        "ok": false,
                    ])
                }
                #endif
                downstream.finish(throwing: Self.transportFailure(attemptFailure))
                return
            }

            if downstream.isCancelled {
                // The upstream completed and was recorded; nobody is listening.
                downstream.finish()
                return
            }
            switch sensitiveMode {
            case .eventStream(let sanitizer):
                if let tail = sanitizer.finish(), !tail.isEmpty {
                    downstream.yield(GatewayResponseChunk(body: tail, isFinal: false))
                }
            case .buffered:
                let body = SensitiveResponseBody.sanitizeBufferedBody(
                    sensitiveBuffer, secrets: redactedValues)
                if !body.isEmpty {
                    downstream.yield(GatewayResponseChunk(body: body, isFinal: false))
                }
            case .controlled(let body):
                if !body.isEmpty {
                    downstream.yield(GatewayResponseChunk(body: body, isFinal: false))
                }
            case .ordinary, .suppressed:
                break
            }
            #if DEBUG
            if debugShouldLog {
                let now = Date()
                let durationMs = Int((now.timeIntervalSince(debugStartedAt) * 1000.0).rounded())
                let ttftMs = debugFirstByteAt.map { Int(($0.timeIntervalSince(debugStartedAt) * 1000.0).rounded()) }
                let status = debugLastStatus ?? 0
                var fields: [String: Any] = [
                    "host": url.host ?? "",
                    "method": method,
                    "path": DebugTelemetryBridge.preview(url.path, maxChars: 120),
                    "status": status,
                    "is_model": isConfiguredModelWrite || requestMayRetry,
                    "is_mcp": admittedByMCPGrant,
                    "attempts": attemptNumber,
                    "duration_ms": durationMs,
                    "resp_bytes": debugResponseBytes,
                    "ok": (200...399).contains(status),
                ]
                if let ttftMs { fields["ttft_ms"] = ttftMs }
                DebugTelemetryBridge.record("gateway.http.done", fields: fields)
            }
            #endif
            downstream.yield(GatewayResponseChunk(isFinal: true))
            downstream.finish()
            return
        }
    }

    /// Sleeps for `delay` before starting the next retry attempt, cancelling
    /// immediately if the downstream consumer disconnects. Returns `false`
    /// (having already finished `downstream`) when the retry must not proceed.
    private nonisolated func sleepBeforeRetry(
        _ delay: TimeInterval,
        downstream: GatewayDownstream
    ) async -> Bool {
        if downstream.isCancelled {
            downstream.finish()
            return false
        }
        let sleepTask = Task { [clock] in
            try await clock.sleep(for: delay)
        }
        let token = downstream.onCancellation { sleepTask.cancel() }
        defer { downstream.removeCancellationHandler(token) }
        do {
            try await sleepTask.value
        } catch {
            if downstream.isCancelled {
                downstream.finish()
            } else {
                downstream.finish(throwing: ModelGatewayError.upstreamFailed("retry cancelled"))
            }
            return false
        }
        if downstream.isCancelled {
            downstream.finish()
            return false
        }
        return true
    }

    // MARK: - Cloud-origin inspection

    /// Reads a 401/503 answer from an inspected origin far enough to decide
    /// (spec/v1/tono-account.md §5). Every consumed event is returned so a
    /// forwarded answer reaches the Worker byte-identical; any other first
    /// event is returned untouched for the ordinary loop.
    private nonisolated static func inspectCloudAnswer(
        _ events: inout AsyncStream<UpstreamAttemptEvent>.Iterator,
        url: URL,
        policy: TonoCloudResponsePolicy
    ) async -> (decision: TonoCloudResponsePolicy.Decision,
                billing: TonoCloudResponsePolicy.BillingNotice?,
                consumed: [UpstreamAttemptEvent]) {
        guard let first = await events.next() else { return (.forward, nil, []) }
        guard case .response(let status, let headers) = first,
              policy.inspects(url: url, status: status) else {
            return (.forward, nil, [first])
        }
        // §11: a 402 that cannot be read in full is still a credits answer.
        let unreadBilling: TonoCloudResponsePolicy.BillingNotice? =
            status == 402 ? .unspecifiedCredits : nil
        var consumed = [first]
        var body = Data()
        while let event = await events.next() {
            consumed.append(event)
            switch event {
            case .response:
                continue
            case .data(let data):
                body.append(data)
                if body.count > TonoCloudResponsePolicy.inspectBodyLimit {
                    return (.forward, unreadBilling, consumed)
                }
            case .finished(let error):
                guard error == nil else { return (.forward, unreadBilling, consumed) }
                return (policy.decide(url: url, status: status, headers: headers, body: body),
                        policy.billingNotice(url: url, status: status, headers: headers, body: body),
                        consumed)
            }
        }
        return (.forward, unreadBilling, consumed)
    }

    // MARK: - Resumed delivery

    /// Tri-state parse of `x-pdsh-resume-from`.
    ///
    /// `.absent` is a fresh request. `.invalid` covers an empty, non-decimal,
    /// negative or overflowing value, and a second differently-cased spelling
    /// of the same logical header (the caller must not guess which one wins).
    nonisolated static func resumeOffset(_ headers: [String: String]) -> ResumeOffset {
        let matches = headers.filter { $0.key.lowercased() == GatewayRequest.resumeFromHeader }
        guard let header = matches.first else { return .absent }
        guard matches.count == 1 else { return .invalid }
        let trimmed = header.value.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty,
              trimmed.utf8.allSatisfy({ $0 >= 0x30 && $0 <= 0x39 }),
              let offset = Int(trimmed),
              offset >= 0 else {
            return .invalid
        }
        return .valid(offset)
    }

    /// Parsed logical resume header. Kept separate from `Int?` so an absent
    /// header is never confused with a malformed one.
    enum ResumeOffset: Equatable {
        case absent
        case valid(Int)
        case invalid
    }

    /// Serves the bytes after `offset` of a committed response body.
    ///
    /// A Worker whose downstream consumer stopped pulling (a suspended WebKit
    /// page) aborts its fetch; the host gateway keeps receiving the upstream
    /// body and commits it to the response log. The Worker's resume request
    /// then reads the suffix from disk, so a completed model response is never
    /// lost at a delivery boundary and the upstream is never contacted twice.
    private nonisolated func serveResume(key: String,
                                         offset: Int,
                                         downstream: GatewayDownstream) async {
        guard let log = responseLog else {
            downstream.finish(throwing: ModelGatewayError.upstreamFailed(
                "the host response log is not configured"))
            return
        }
        await log.beginResume(key: key)
        defer { Task { await log.endResume(key: key) } }
        let deadline = Date().addingTimeInterval(ModelGatewayConfiguration.defaultResumeWaitSeconds)
        while true {
            if downstream.isCancelled {
                downstream.finish()
                return
            }
            if coordinator.isShutDown {
                downstream.finish(throwing: ModelGatewayError.shuttingDown)
                return
            }
            switch await log.replay(key: key, offset: offset) {
            case .replay(let replay):
                metricsStore.recordResumeHit(bytes: replay.body.count - offset)
                emitResponseReceipt(GatewayResponseReceipt(key: key,
                                                           status: replay.status,
                                                           bodyBytes: replay.body.count,
                                                           disposition: .resumed))
                var headers = Self.filteredResponseHeaders(replay.headers)
                headers[GatewayRequest.resumedHeader] = "1"
                downstream.yield(GatewayResponseChunk(status: replay.status,
                                                      headers: headers,
                                                      body: Data(),
                                                      isFinal: false))
                let suffix = replay.body.dropFirst(offset)
                var start = suffix.startIndex
                while start < suffix.endIndex {
                    if downstream.isCancelled {
                        downstream.finish()
                        return
                    }
                    let end = suffix.index(start, offsetBy: min(16 * 1024,
                                                               suffix.distance(from: start,
                                                                               to: suffix.endIndex)))
                    downstream.yield(GatewayResponseChunk(body: Data(suffix[start..<end])))
                    start = end
                }
                downstream.yield(GatewayResponseChunk(isFinal: true))
                downstream.finish()
                return
            case .offsetOutOfRange:
                downstream.finish(throwing: ModelGatewayError.invalidRequest(
                    "resume offset is past the recorded response body"))
                return
            case .missing:
                break
            }
            if Date() >= deadline {
                metricsStore.recordResumeMiss()
                downstream.finish(throwing: ModelGatewayError.upstreamFailed(
                    "the previously delivered response is not committed yet"))
                return
            }
            try? await Task.sleep(nanoseconds: 50_000_000)
        }
    }

    // MARK: - Request construction

    private nonisolated func makeURLRequest(_ request: GatewayRequest,
                                            method: String,
                                            url: URL,
                                            credential: Credential,
                                            officialWeb: Bool) -> URLRequest {
        var upstream = URLRequest(url: url)
        upstream.httpMethod = method
        upstream.timeoutInterval = configuration.upstreamRequestTimeout
        upstream.cachePolicy = .reloadIgnoringLocalCacheData
        for (name, value) in request.headers {
            let lowercased = name.lowercased()
            if Self.droppedRequestHeaders.contains(lowercased)
                || (lowercased.hasPrefix("x-pdsh-") && !Self.keepsJournalKey(lowercased, for: url)) {
                continue
            }
            // A host-managed header's Worker value is a non-secret placeholder.
            // The host credential router injects the real, scoped value (or
            // nothing at all); the placeholder must never reach the server.
            if value == Self.hostManagedHeaderPlaceholder
                || (officialWeb && Self.alternateAPIKeyHeaders.contains(lowercased)) { continue }
            upstream.setValue(value, forHTTPHeaderField: name)
        }
        // The worker's Authorization (plain or `X-PDSH-Upstream-Authorization`)
        // was removed above; the host credential is the only one sent.
        credential.apply(to: &upstream)
        if !request.body.isEmpty {
            upstream.httpBody = request.body
        }
        return upstream
    }

    /// Value the Worker puts in a header whose real value is injected by the
    /// host-side MCP credential router. Kept in sync with
    /// `plugins/phone-mcp/src/schema.ts`.
    public static let hostManagedHeaderPlaceholder = "phone-host-injects-mcp-key"

    /// Headers that must not be copied from the worker's proxy request.
    /// The tool-journal key reaches the app's own loopback tool endpoints (the Bot MCP
    /// listener forwards native tools); every other `x-pdsh-*` header, and the key for any
    /// non-loopback upstream, is dropped (gateway-security.md §3).
    static func keepsJournalKey(_ lowercasedName: String, for url: URL) -> Bool {
        guard lowercasedName == "x-pdsh-idempotency-key", let host = url.host?.lowercased() else { return false }
        return host == "127.0.0.1" || host == "::1" || host == "[::1]" || host == "localhost"
    }

    private static let droppedRequestHeaders: Set<String> = [
        "authorization", "proxy-authorization", "host", "connection",
        "content-length", "transfer-encoding", "accept-encoding", "expect",
        "upgrade", "te", "trailer", "proxy-connection",
        // The Worker's same-origin XHR carries the loopback launch cookie and
        // a loopback Referer. They authenticate this origin, not the upstream.
        "cookie", "cookie2", "referer", "referrer",
    ]

    private static let alternateAPIKeyHeaders: Set<String> = ["x-api-key", "api-key", "x-dsh-auth-token"]

    /// True when the Worker supplied a credential the gateway replaces. Plain
    /// `Authorization` is the loopback bridge token/Worker header;
    /// `X-PDSH-Upstream-Authorization` is the §6 relay of an upstream value.
    private nonisolated static func hasWorkerCredentialHeaders(_ headers: [String: String]) -> Bool {
        headers.keys.contains { name in
            switch name.lowercased() {
            case "authorization", "proxy-authorization", "x-pdsh-upstream-authorization":
                return true
            default:
                return false
            }
        }
    }

    /// Headers that must not be copied from the upstream response: URLSession
    /// already decoded the content encoding, the loopback layer owns the
    /// framing, and browser control headers must not act on the loopback
    /// origin (launch cookie / alternative service).
    private static let droppedResponseHeaders: Set<String> = [
        "connection", "keep-alive", "proxy-authenticate", "proxy-authorization",
        "te", "trailer", "transfer-encoding", "upgrade", "content-length",
        "content-encoding", "set-cookie", "set-cookie2", "clear-site-data",
        "alt-svc", "alt-used",
    ]

    /// Response headers whose values are protocol/framing inputs rather than
    /// untrusted diagnostic text. Only this small allow list keeps its
    /// protocol meaning instead of being blindly substituted: the media type
    /// is validated below, and the two MCP transport headers must stay exact
    /// for the client to keep its session. Everything else (date, etag,
    /// last-modified, vary, retry-after, ...) is still exact-value redacted
    /// because an upstream can echo the injected credential in any diagnostic
    /// header.
    private static let structuralResponseHeaders: Set<String> = [
        "content-type", "mcp-session-id", "mcp-protocol-version",
    ]

    private nonisolated static func filteredResponseHeaders(
        _ headers: [String: String],
        redacting secrets: [String] = []
    ) -> [String: String] {
        var filtered: [String: String] = [:]
        for (name, value) in headers {
            let lowercased = name.lowercased()
            guard !droppedResponseHeaders.contains(lowercased) else { continue }
            guard structuralResponseHeaders.contains(lowercased) else {
                filtered[lowercased] = redactingSecrets(value, in: secrets)
                continue
            }
            switch lowercased {
            case "content-type":
                // Only a valid media type (plus well-formed, secret-free
                // parameters) is forwarded. A short injected value must not
                // rewrite "application/json"/"text/event-stream", and a
                // header that is exactly the credential is not a usable media
                // type, so it is replaced with a neutral one rather than
                // echoed.
                filtered[lowercased] = secrets.isEmpty
                    ? value
                    : sanitizedContentType(value, secrets: secrets)
            default:
                // mcp-session-id / mcp-protocol-version: exact values are
                // needed by the client. If the value contains an injected
                // credential anywhere (including a prefix/suffix wrapper),
                // withhold the header (fail closed) instead of forwarding a
                // secret or substituting a broken protocol value.
                if secrets.contains(where: { value.contains($0) }) { continue }
                filtered[lowercased] = value
            }
        }
        filtered["cache-control"] = "no-store"
        return filtered
    }

    /// Validates an upstream content-type before the Worker sees it. The media
    /// type must be a real `type/subtype`; parameters are kept only when they
    /// are syntactically well formed and do not contain an exact injected
    /// value. The media type itself is never substring-rewritten: a short
    /// credential such as "a" must not turn "application/json" into a broken
    /// value.
    private nonisolated static func sanitizedContentType(
        _ value: String,
        secrets: [String]
    ) -> String {
        let fallback = "application/octet-stream"
        let components = value.split(separator: ";", omittingEmptySubsequences: false)
        let mediaType = (components.first.map { String($0) } ?? "")
            .trimmingCharacters(in: .whitespacesAndNewlines)
        guard isValidMediaType(mediaType) else { return fallback }
        // The two media types that give the response its protocol structure
        // are known values, not attacker-controlled text: a short credential
        // such as "a" must not rewrite "application/json" or
        // "text/event-stream". An unknown (but syntactically valid) media type
        // is still untrusted text, so fail closed when it embeds an injected
        // value rather than echoing it through the protocol header.
        let knownStructuralMediaTypes: Set<String> = [
            "application/json", "text/event-stream",
        ]
        let lowercasedMediaType = mediaType.lowercased()
        if !knownStructuralMediaTypes.contains(lowercasedMediaType),
           secrets.contains(where: { mediaType.contains($0) }) {
            return fallback
        }
        var result = mediaType
        for component in components.dropFirst() {
            let parameter = component.trimmingCharacters(in: .whitespacesAndNewlines)
            guard let separator = parameter.firstIndex(of: "=") else { continue }
            let name = parameter[..<separator]
                .trimmingCharacters(in: .whitespaces)
                .lowercased()
            let rawValue = parameter[parameter.index(after: separator)...]
                .trimmingCharacters(in: .whitespaces)
            guard isValidContentTypeToken(name),
                  !secrets.contains(name),
                  isValidContentTypeParameterValue(rawValue),
                  !secrets.contains(where: { rawValue.contains($0) }) else {
                continue
            }
            result += "; \(name)=\(rawValue)"
        }
        return result
    }

    private nonisolated static func isValidMediaType(_ value: String) -> Bool {
        guard let separator = value.firstIndex(of: "/") else { return false }
        let type = value[..<separator]
        let subtype = value[value.index(after: separator)...]
        return isValidContentTypeToken(String(type))
            && isValidContentTypeToken(String(subtype))
    }

    private nonisolated static func isValidContentTypeToken(_ value: String) -> Bool {
        guard !value.isEmpty else { return false }
        let separators = CharacterSet(charactersIn: "()<>@,;:\\\"/[]?={} \t")
        return value.unicodeScalars.allSatisfy { scalar in
            scalar.value >= 0x21 && scalar.value <= 0x7E
                && !separators.contains(scalar)
        }
    }

    private nonisolated static func isValidContentTypeParameterValue(_ value: String) -> Bool {
        guard !value.isEmpty else { return false }
        if value.hasPrefix("\"") {
            guard value.count >= 2, value.hasSuffix("\"") else { return false }
            let inner = value.dropFirst().dropLast()
            return inner.unicodeScalars.allSatisfy { scalar in
                scalar.value >= 0x20 && scalar.value != 0x7F
            }
        }
        return isValidContentTypeToken(value)
    }

    /// The sensitive-response kind for this exchange, or `nil` for an ordinary
    /// pass-through. The official Search/Fetch route is always sensitive even
    /// though it is neither an MCP grant nor a header-map credential, so the
    /// boolean "is sensitive" alone would mislabel its diagnostic as MCP.
    /// Internal so the kind selection is pinned independently of URLSession.
    nonisolated static func sensitiveResponseKind(
        webTool: Bool,
        request: GatewayRequest,
        credential: Credential,
        admittedByMCPGrant: Bool
    ) -> SensitiveResponseKind? {
        if webTool { return .webTool }
        if isSensitiveMCPResponse(request,
                                  credential: credential,
                                  admittedByMCPGrant: admittedByMCPGrant) {
            return .mcp
        }
        return nil
    }

    /// True when this exchange must take the sensitive response path. MCP is a
    /// property of the call, not of the credential kind: the exact-URL egress
    /// grant and the Worker's placeholder are the primary markers, so a scalar
    /// `.bearer`/`.apiKey` MCP credential is just as sensitive as a `.headers`
    /// map. The non-empty map stays a defensive fallback because the scoped MCP
    /// credential router is its only producer today; the credential kind alone
    /// never decides.
    private nonisolated static func isSensitiveMCPResponse(
        _ request: GatewayRequest,
        credential: Credential,
        admittedByMCPGrant: Bool
    ) -> Bool {
        if admittedByMCPGrant { return true }
        if request.headers.values.contains(where: { $0 == hostManagedHeaderPlaceholder }) {
            return true
        }
        if case .headers(let headers) = credential.kind, !headers.isEmpty {
            return true
        }
        return false
    }

    /// Whether this credential applied real header material to the request.
    /// A `.headers` credential has an empty `value` (the values live in the
    /// associated map), so the scalar check alone would let a redirected MCP
    /// request reuse those headers for a different path/host.
    private nonisolated static func credentialCarriesSecret(_ credential: Credential) -> Bool {
        switch credential.kind {
        case .none:
            return false
        case .headers(let headers):
            return !headers.isEmpty
        case .bearer, .apiKey:
            return !credential.value.isEmpty
        }
    }

    /// Exact values this credential injected, longest first. Redaction must not
    /// depend on the credential kind either: a scalar bearer is injected as
    /// `Authorization: Bearer <value>`, so both the complete header value and
    /// its credential part are candidates for an upstream echo.
    private nonisolated static func credentialSecretValues(_ credential: Credential) -> [String] {
        switch credential.kind {
        case .none:
            return []
        case .headers(let headers):
            var values: [String] = []
            for (name, value) in headers where !value.isEmpty {
                values.append(value)
                // A server that echoes only the credential part of a standard
                // Authorization value (for example "mcp-token" from
                // "Bearer mcp-token") is still echoing the exact injected
                // secret. Derive that part from the header the host actually
                // injected; this is not a guessed token-shape regex.
                guard Self.schemeBearingCredentialHeaders.contains(name.lowercased()),
                      let separator = value.firstIndex(where: { $0 == " " || $0 == "\t" }) else {
                    continue
                }
                let scheme = value[..<separator].lowercased()
                guard Self.standardAuthorizationSchemes.contains(scheme) else { continue }
                let remainder = value[value.index(after: separator)...]
                    .trimmingCharacters(in: .whitespacesAndNewlines)
                if !remainder.isEmpty {
                    values.append(remainder)
                }
            }
            return sortedSecretValues(values)
        case .bearer:
            guard !credential.value.isEmpty else { return [] }
            return sortedSecretValues([credential.value, "Bearer \(credential.value)"])
        case .apiKey:
            guard !credential.value.isEmpty else { return [] }
            return [credential.value]
        }
    }

    private nonisolated static func sortedSecretValues(_ values: [String]) -> [String] {
        Array(Set(values))
            .sorted { lhs, rhs in
                lhs.count == rhs.count ? lhs < rhs : lhs.count > rhs.count
            }
    }

    private static let schemeBearingCredentialHeaders: Set<String> = [
        "authorization", "proxy-authorization",
    ]

    /// Standard authentication schemes whose value is followed by the actual
    /// credential. Only these headers get the exact-suffix variant; arbitrary
    /// header values with spaces are left untouched.
    private static let standardAuthorizationSchemes: Set<String> = [
        "bearer", "basic", "token",
    ]

    private nonisolated static func redactingSecrets(_ text: String,
                                                     in secrets: [String]) -> String {
        // gw-resp-004: a diagnostic header has no protocol meaning, so a value
        // that contains any injected secret is replaced whole. A substring
        // rewrite would forward attacker-shaped text around a placeholder and
        // is harder to judge at a glance.
        secrets.contains(where: { !$0.isEmpty && text.contains($0) })
            ? "[redacted]"
            : text
    }

    private nonisolated static func isRetryableStatus(_ status: Int) -> Bool {
        status == 429 || (500...599).contains(status)
    }

    /// GET/HEAD are safe to replay on any allowed host. POST is retryable only
    /// when the exact endpoint is explicitly configured by the host.
    nonisolated static func isReplaySafeRequest(method: String,
                                                url: URL,
                                                replaySafeModelEndpoints: Set<String>) -> Bool {
        switch method.uppercased() {
        case "GET", "HEAD": return true
        case "POST":
            return replaySafeModelEndpoints.contains { configured in
                guard let endpoint = URLComponents(string: configured),
                      endpoint.user == nil, endpoint.password == nil,
                      endpoint.query == nil, endpoint.fragment == nil,
                      let configuredURL = endpoint.url,
                      let endpointScheme = configuredURL.scheme?.lowercased(),
                      let requestScheme = url.scheme?.lowercased(),
                      let endpointHost = configuredURL.host?.lowercased(),
                      let requestHost = url.host?.lowercased(),
                      endpointScheme == requestScheme,
                      endpointHost == requestHost,
                      configuredURL.path == url.path else { return false }
                func port(_ value: URL, scheme: String) -> Int? {
                    value.port ?? (scheme == "https" ? 443 : (scheme == "http" ? 80 : nil))
                }
                return port(configuredURL, scheme: endpointScheme)
                    == port(url, scheme: requestScheme)
            }
        default: return false
        }
    }

    /// True when the request targets a real model-protocol write operation
    /// under one of the host's configured model provider base URLs (matching
    /// `ModelProviderEndpointPaths` on iOS and `LoopbackModelProxy` on Android).
    ///
    /// Admits only exact protocol routes on the exact scheme/host/effective-port:
    /// - `POST`: `<root>/messages`, `<root>/messages/count_tokens`, `<root>/files`,
    ///   `<base>/files`, `<base>/chat/completions`, `<base>/completions`,
    ///   `<base>/responses`, `<base>/responses/<id>`
    /// - `DELETE`: `<root>/files/<id>`, `<base>/files/<id>`
    /// where `<root>` is `<base>/v1` (reusing `<base>` if it already ends in `/v1`).
    /// Unrelated paths on the same host return `false` and stay subject to Bot
    /// egress write approval.
    nonisolated static func isModelProtocolRequest(method: String,
                                                   url: URL,
                                                   modelProtocolBaseURLs: Set<String>) -> Bool {
        guard !modelProtocolBaseURLs.isEmpty else { return false }
        let upperMethod = method.uppercased()
        guard upperMethod == "POST" || upperMethod == "DELETE" else { return false }
        guard let requestScheme = url.scheme?.lowercased(),
              requestScheme == "https" || requestScheme == "http",
              let requestHost = url.host?.lowercased(), !requestHost.isEmpty else { return false }
        let requestPort = url.port ?? (requestScheme == "https" ? 443 : 80)
        let requestPath = ModelGatewayCredentialRouting.normalizedPath(url.path)

        return modelProtocolBaseURLs.contains { rawBase in
            guard let baseComponents = URLComponents(string: rawBase),
                  baseComponents.user == nil, baseComponents.password == nil,
                  baseComponents.query == nil, baseComponents.fragment == nil,
                  let baseURL = baseComponents.url,
                  let baseScheme = baseURL.scheme?.lowercased(),
                  baseScheme == requestScheme,
                  let baseHost = baseURL.host?.lowercased(),
                  baseHost == requestHost else { return false }
            let basePort = baseURL.port ?? (baseScheme == "https" ? 443 : 80)
            guard basePort == requestPort else { return false }

            let base = ModelGatewayCredentialRouting.normalizedPath(baseURL.path)
            let root: String
            if base == "/" {
                root = "/v1"
            } else if base.hasSuffix("/v1") {
                root = base
            } else {
                root = base + "/v1"
            }
            let normalizedRootFiles = ModelGatewayCredentialRouting.normalizedPath(root + "/files")
            let normalizedBaseFiles = ModelGatewayCredentialRouting.normalizedPath(base + "/files")
            let normalizedBaseResponses = ModelGatewayCredentialRouting.normalizedPath(base + "/responses")

            switch upperMethod {
            case "POST":
                let exact: Set<String> = Set([
                    root + "/messages",
                    root + "/messages/count_tokens",
                    root + "/files",
                    base + "/files",
                    base + "/chat/completions",
                    base + "/completions",
                    base + "/responses",
                ].map { ModelGatewayCredentialRouting.normalizedPath($0) })
                if exact.contains(requestPath) { return true }
                return requestPath.hasPrefix(normalizedBaseResponses + "/")
            case "DELETE":
                return requestPath.hasPrefix(normalizedRootFiles + "/")
                    || requestPath.hasPrefix(normalizedBaseFiles + "/")
            default:
                return false
            }
        }
    }

    /// Builds the terminal transport failure without losing the URLSession
    /// error identity (`GatewaySessionCoordinator` forwards it from
    /// `didCompleteWithError`). The reason is capped and newline-free because
    /// it is echoed into the `/v1/http` response body and the run log.
    nonisolated static func transportFailure(_ error: Error?) -> ModelGatewayError {
        let bridged = error as NSError?
        let domain = bridged?.domain ?? NSURLErrorDomain
        let code = bridged?.code ?? URLError.unknown.rawValue
        let raw = bridged?.localizedDescription ?? "the connection ended without a response"
        let reason = String(raw
            .replacingOccurrences(of: "\r", with: " ")
            .replacingOccurrences(of: "\n", with: " ")
            .prefix(256))
        return .transportFailure(reason: reason,
                                 underlyingDomain: domain,
                                 underlyingCode: code)
    }

    /// `Retry-After` in seconds or as an HTTP date.
    nonisolated static func retryAfter(headers: [String: String], now: Date) -> TimeInterval? {
        guard let raw = headers["retry-after"]?.trimmingCharacters(in: .whitespacesAndNewlines),
              !raw.isEmpty else {
            return nil
        }
        if let seconds = Double(raw), seconds >= 0 {
            return seconds
        }
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.timeZone = TimeZone(identifier: "GMT")
        formatter.dateFormat = "EEE, dd MMM yyyy HH:mm:ss zzz"
        guard let date = formatter.date(from: raw) else { return nil }
        return max(0, date.timeIntervalSince(now))
    }
}

// MARK: - Loopback bridge

/// Closure-shaped adapter the facade maps onto `HTTPEgress`.
///
/// The facade's conformance converts `HTTPEgressRequest` to `GatewayRequest`
/// and each `GatewayResponseChunk` to `HTTPEgressChunk`; this type exists so
/// that `PhoneDSHGateway` does not import `PhoneDSHLoopback`
/// (the module dependency direction of PLAN §2.1).
public struct GatewayEgressAdapter: Sendable {
    public let gateway: ModelGateway

    public init(gateway: ModelGateway) {
        self.gateway = gateway
    }

    public func handle(_ request: GatewayRequest) -> AsyncThrowingStream<GatewayResponseChunk, Error> {
        gateway.handle(request)
    }

    /// The function form a facade stores in its `HTTPEgress` conformance.
    public var handler: @Sendable (GatewayRequest) -> AsyncThrowingStream<GatewayResponseChunk, Error> {
        { [gateway] request in
            gateway.handle(request)
        }
    }
}
