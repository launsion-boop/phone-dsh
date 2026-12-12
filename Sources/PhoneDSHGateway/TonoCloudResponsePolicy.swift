// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — PhoneDSHGateway: cloud-origin 401/503 policy.
//
// spec/v1/tono-account.md §5–§6. The phoneDSH cloud service answers an
// expired user token with 401 `credential_expired` and a temporarily
// unreachable account service with 503 `identity_unavailable`. Both are
// rejections before any model work, so the gateway may re-send them even for
// a non-replay-safe POST: the first after the credential provider produced a
// different credential, the second after `Retry-After`. Every other answer is
// forwarded exactly as before. The shared cases
// (`spec/v1/golden/tono-account/cases.json`, `cloud_responses`) judge
// `decide(url:status:headers:body:)`.
//
// §11 (PC-20261121-cloud-wallet-credits): a 402 from the cloud origin is a
// credits answer. It is never re-sent; `creditsCondition(url:status:body:)`
// classifies it (`credits_responses`) so the host can raise one notice.
//
// §13.9 (PC-20261210-wallet-topup-v1): a 429 `concurrency_limit` is the third
// billing answer. It is never re-sent and never counted as
// `insufficient_credits`; `billingNotice(url:status:headers:body:)` reports all
// three (plus §11's `unspecified` 402) as one value the app can render.

import Foundation

/// Decides what the gateway does with a 401/503 answer from the cloud origin.
public struct TonoCloudResponsePolicy: Equatable, Sendable {
    /// One exact origin: lowercased scheme and host, effective port.
    public struct Origin: Hashable, Sendable {
        public var scheme: String
        public var host: String
        public var port: Int

        public init?(_ url: URL) {
            guard let scheme = url.scheme?.lowercased(),
                  scheme == "https" || scheme == "http",
                  let host = url.host?.lowercased(), !host.isEmpty else { return nil }
            self.scheme = scheme
            self.host = host
            self.port = url.port ?? (scheme == "https" ? 443 : 80)
        }
    }

    public enum Decision: Equatable, Sendable {
        /// Hand the answer to the Worker unchanged.
        case forward
        /// Invalidate the injected credential, re-resolve it and re-send once
        /// if the value changed.
        case refreshRetry
        /// Wait this many seconds and re-send.
        case retryAfter(TimeInterval)
    }

    /// §11: what a cloud-origin 402 says about the account's credits.
    public enum CreditsCondition: String, Equatable, Sendable {
        /// `error.code` `credits_not_claimed`: the person has not claimed yet.
        case notClaimed = "not_claimed"
        /// `error.code` `insufficient_credits`: the credits are used up.
        case insufficient
        /// Any other cloud-origin 402 (no known code, unreadable body).
        case unspecified
    }

    /// §13.9: the billing answers a metered route can return. All of them are
    /// surfaced to the person and **none** is retried.
    public enum BillingAnswer: Equatable, Sendable {
        case creditsNotClaimed
        case insufficientCredits
        /// 429 `concurrency_limit`: every credit is reserved by requests in
        /// flight; wait for `Retry-After` and try again later.
        case concurrencyLimited(retryAfterSeconds: TimeInterval)
    }

    /// §11 + §13.9: one billing answer as the host reports it. Unlike
    /// ``BillingAnswer`` it also keeps §11's `unspecified` 402 — a cloud-origin
    /// 402 whose body could not be read still needs the wallet-following
    /// guidance — and shortens §6's 1 s default to `nil`, so the UI can say
    /// 「稍后再试」 instead of naming a made-up count.
    public enum BillingNotice: Equatable, Sendable {
        case creditsNotClaimed
        case insufficientCredits
        /// §11: a 402 with no known `error.code` (or an unreadable body).
        case unspecifiedCredits
        /// §13.9: never `insufficient_credits`, never retried.
        case concurrencyLimited(retryAfterSeconds: Int?)

        /// §11: the notice for one credits condition.
        public init(_ condition: CreditsCondition) {
            switch condition {
            case .notClaimed: self = .creditsNotClaimed
            case .insufficient: self = .insufficientCredits
            case .unspecified: self = .unspecifiedCredits
            }
        }
    }

    public static let creditsNotClaimedCode = "credits_not_claimed"
    public static let insufficientCreditsCode = "insufficient_credits"
    public static let concurrencyLimitCode = "concurrency_limit"

    /// The production cloud origin (`https://pdsh.tonoai.cn`).
    public static let cloudOrigin = "https://pdsh.tonoai.cn"
    /// At most this many body bytes are read before deciding.
    public static let inspectBodyLimit = 16_384
    /// Re-sends after `credential_expired`, per request.
    public static let credentialRetryMax = 1
    /// Re-sends after `identity_unavailable`, per request.
    public static let identityRetryMax = 2
    /// Delay when `Retry-After` is absent or unusable.
    public static let identityRetryDefaultSeconds: TimeInterval = 1
    /// Upper bound for one `Retry-After` wait.
    public static let identityRetryCapSeconds: TimeInterval = 30

    public static let credentialExpiredCode = "credential_expired"
    public static let identityUnavailableCode = "identity_unavailable"

    /// The production policy: only the cloud origin.
    public static let production = TonoCloudResponsePolicy(origins: [cloudOrigin])
    /// A policy that never inspects anything.
    public static let disabled = TonoCloudResponsePolicy(origins: [])

    public let origins: Set<Origin>

    /// - Parameter origins: absolute origins (`scheme://host[:port]`). Tests
    ///   pass a loopback origin; production uses ``production``.
    public init(origins: [String]) {
        self.origins = Set(origins.compactMap { URL(string: $0).flatMap(Origin.init) })
    }

    /// True when the request's exact origin is one this policy inspects.
    public func applies(to url: URL) -> Bool {
        guard let origin = Origin(url) else { return false }
        return origins.contains(origin)
    }

    /// True for a status whose body must be read before anything is forwarded.
    /// A 429 is read only to recognise `concurrency_limit` (§13.9); its
    /// decision stays ``Decision/forward`` so no billing answer is re-sent.
    public func inspects(url: URL, status: Int) -> Bool {
        (status == 401 || status == 402 || status == 429 || status == 503) && applies(to: url)
    }

    /// §11: the credits condition of one answer, or `nil` when it is not a
    /// 402 from an inspected origin. Only `error.code` is read.
    public func creditsCondition(url: URL, status: Int, body: Data) -> CreditsCondition? {
        guard status == 402, applies(to: url) else { return nil }
        return Self.creditsCondition(status402Body: body)
    }

    /// §11 for a 402 already known to come from the cloud origin (the ASR
    /// handshake passes an empty body when the platform hides it).
    public static func creditsCondition(status402Body body: Data) -> CreditsCondition {
        guard body.count <= inspectBodyLimit,
              let object = try? JSONSerialization.jsonObject(with: body) as? [String: Any],
              let error = object["error"] as? [String: Any],
              let code = error["code"] as? String else { return .unspecified }
        switch code {
        case creditsNotClaimedCode: return .notClaimed
        case insufficientCreditsCode: return .insufficient
        default: return .unspecified
        }
    }

    /// §13.9: a 402 or a 429 `concurrency_limit` from an inspected origin, or `nil`
    /// for anything else. Only `error.code` and `Retry-After` are read.
    public func billingAnswer(url: URL, status: Int, headers: [String: String], body: Data) -> BillingAnswer? {
        guard applies(to: url) else { return nil }
        if status == 402 {
            switch Self.creditsCondition(status402Body: body) {
            case .notClaimed: return .creditsNotClaimed
            case .insufficient: return .insufficientCredits
            case .unspecified: return nil
            }
        }
        guard status == 429, Self.errorCodes(body).contains(Self.concurrencyLimitCode) else { return nil }
        let raw = headers.first { $0.key.lowercased() == "retry-after" }?.value
        return .concurrencyLimited(retryAfterSeconds: Self.retryAfterSeconds(raw))
    }

    /// §11 + §13.9: the one billing answer this response carries, or `nil`.
    /// Built on ``billingAnswer(url:status:headers:body:)``, so the three §13.9
    /// codes are judged by exactly one function.
    public func billingNotice(url: URL, status: Int, headers: [String: String],
                              body: Data) -> BillingNotice? {
        guard applies(to: url) else { return nil }
        switch billingAnswer(url: url, status: status, headers: headers, body: body) {
        case .creditsNotClaimed?: return .creditsNotClaimed
        case .insufficientCredits?: return .insufficientCredits
        case .concurrencyLimited?:
            return .concurrencyLimited(retryAfterSeconds: Self.retryAfterHeaderSeconds(headers))
        case nil:
            // §11: a 402 this policy could not name is still a credits answer.
            return status == 402 ? .unspecifiedCredits : nil
        }
    }

    /// The decision for one complete (at most ``inspectBodyLimit`` bytes) answer.
    public func decide(url: URL, status: Int, headers: [String: String], body: Data) -> Decision {
        guard inspects(url: url, status: status), body.count <= Self.inspectBodyLimit else {
            return .forward
        }
        let codes = Self.errorCodes(body)
        if status == 401, codes.contains(Self.credentialExpiredCode) {
            return .refreshRetry
        }
        if status == 503, codes.contains(Self.identityUnavailableCode) {
            let raw = headers.first { $0.key.lowercased() == "retry-after" }?.value
            return .retryAfter(Self.retryAfterSeconds(raw))
        }
        return .forward
    }

    /// §6: a non-negative ASCII decimal integer of seconds, capped; anything
    /// else (absent, negative, fractional, an HTTP date) is the default.
    public static func retryAfterSeconds(_ raw: String?) -> TimeInterval {
        headerSeconds(raw) ?? identityRetryDefaultSeconds
    }

    /// §6/§13.9: the `Retry-After` value of one answer, or `nil` when the header
    /// is absent or unusable — the UI then says 稍后再试 rather than 1 秒.
    public static func retryAfterHeaderSeconds(_ headers: [String: String]) -> Int? {
        let raw = headers.first { $0.key.lowercased() == "retry-after" }?.value
        return headerSeconds(raw).map { Int($0.rounded()) }
    }

    /// §6: the parsed, capped header value; `nil` for anything unusable.
    static func headerSeconds(_ raw: String?) -> TimeInterval? {
        guard let raw else { return nil }
        let trimmed = raw.trimmingCharacters(in: .whitespaces)
        guard !trimmed.isEmpty, trimmed.utf8.count <= 10,
              trimmed.utf8.allSatisfy({ $0 >= 0x30 && $0 <= 0x39 }),
              let seconds = Int(trimmed) else { return nil }
        return min(TimeInterval(seconds), identityRetryCapSeconds)
    }

    /// `error.code` and `error.type` of a JSON object body, when they are strings.
    static func errorCodes(_ body: Data) -> Set<String> {
        guard let object = try? JSONSerialization.jsonObject(with: body) as? [String: Any],
              let error = object["error"] as? [String: Any] else { return [] }
        var codes = Set<String>()
        if let code = error["code"] as? String { codes.insert(code) }
        if let type = error["type"] as? String { codes.insert(type) }
        return codes
    }
}
