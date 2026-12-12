// SPDX-License-Identifier: MIT
// phone-dsh SDK — PhoneDSH: cloud wallet, claim and credits notices.
//
// spec/v1/tono-account.md §10–§11 (PC-20261121-cloud-wallet-credits). The
// wallet is read and claimed only with a signed-in user's access token, never
// an API key. A cloud-origin 402 is classified by the gateway policy and
// posted to `TonoCloudCreditsSignal`; the app's credits store turns it into
// one notice and re-reads the wallet. The shared cases
// (`spec/v1/golden/tono-account/cases.json`: `wallet_responses`,
// `claim_responses`, `credit_display`, `credits_guidance`) judge this file.

import Foundation
import PhoneDSHGateway

public typealias TonoCreditsCondition = TonoCloudResponsePolicy.CreditsCondition
/// §11 + §13.9: the billing answer the host broadcasts (`TonoCloudCreditsSignal`).
public typealias TonoBillingNotice = TonoCloudResponsePolicy.BillingNotice

/// What the wallet page may show. Counters are micro-credit decimal strings.
///
/// §10 required only `available` and `claimable`; §13.1 adds the wallet-topup v1
/// members as **optional**, so a cloud build without them still decodes and the
/// shared §10 cases stay valid: an absent debt is no debt and an absent
/// `can_topup` is `false`.
public struct TonoCloudWallet: Equatable, Sendable {
    public var availableMicroCredits: String
    public var claimable: Bool
    /// `shadow`, `live` or a future value; informational only.
    public var mode: String?
    public var reservedMicroCredits: String?
    /// `gift + paid − debt`; may be negative.
    public var balanceMicroCredits: String?
    public var giftMicroCredits: String?
    public var paidMicroCredits: String?
    public var debtMicroCredits: String?
    /// `nil` when the cloud does not answer the member (§13.1: not `false`).
    public var canTopUp: Bool?

    public init(availableMicroCredits: String,
                claimable: Bool,
                mode: String?,
                reservedMicroCredits: String? = nil,
                balanceMicroCredits: String? = nil,
                giftMicroCredits: String? = nil,
                paidMicroCredits: String? = nil,
                debtMicroCredits: String? = nil,
                canTopUp: Bool? = nil) {
        self.availableMicroCredits = availableMicroCredits
        self.claimable = claimable
        self.mode = mode
        self.reservedMicroCredits = reservedMicroCredits
        self.balanceMicroCredits = balanceMicroCredits
        self.giftMicroCredits = giftMicroCredits
        self.paidMicroCredits = paidMicroCredits
        self.debtMicroCredits = debtMicroCredits
        self.canTopUp = canTopUp
    }

    /// §10 display: credits, truncated to two decimals.
    public var displayCredits: String { TonoCloudWalletProtocol.displayCredits(availableMicroCredits) ?? "0" }

    /// §13.2: the debt as shown in 「已欠费 X 积分，充值后先抵扣」; `nil` when there is none.
    public var displayDebt: String? {
        guard let debtMicroCredits, let value = TonoCreditFormat.debt(debtMicroCredits),
              value != "0" else { return nil }
        return value
    }

    public var hasDebt: Bool { displayDebt != nil }

    /// §13.4: the top-up entry is shown exactly when the cloud allows it.
    public var allowsTopUp: Bool { canTopUp == true }
}

public enum TonoCloudWalletProtocol {
    public static let walletPath = "/v1/wallet"
    public static let claimPath = "/v1/wallet/claim"
    public static let microCreditsPerCredit = 1_000_000
    public static let microCreditsMaxDigits = 30

    public enum ReadOutcome: Equatable, Sendable {
        case wallet(TonoCloudWallet)
        case protocolError
        case unauthorized
        case rejected
        case unavailable
        case transient
    }

    public enum ClaimOutcome: Equatable, Sendable {
        case claimed(grantedNow: Bool, wallet: TonoCloudWallet)
        case protocolError
        case unauthorized
        case rejected
        case unavailable
        case transient
    }

    /// §11 guidance for one credits condition.
    public enum Guidance: String, Equatable, Sendable {
        case claim
        case exhausted
        case unknown
    }

    // MARK: Requests

    public static func walletRequest(origin: URL, accessToken: String) -> URLRequest {
        request(origin: origin, path: walletPath, method: "GET", accessToken: accessToken)
    }

    public static func claimRequest(origin: URL, accessToken: String) -> URLRequest {
        var request = request(origin: origin, path: claimPath, method: "POST", accessToken: accessToken)
        request.httpBody = Data()
        return request
    }

    private static func request(origin: URL, path: String, method: String, accessToken: String) -> URLRequest {
        var request = URLRequest(url: origin.appendingPathComponent(String(path.dropFirst())))
        request.httpMethod = method
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        request.setValue("Bearer \(accessToken)", forHTTPHeaderField: "Authorization")
        return request
    }

    // MARK: Classification

    public static func classifyRead(_ answer: TonoAccountProtocol.Answer?) -> ReadOutcome {
        guard let answer else { return .transient }
        switch answer.status {
        case 200..<300:
            guard let object = jsonObject(answer.body), let wallet = wallet(object) else { return .protocolError }
            return .wallet(wallet)
        case 401: return .unauthorized
        case 403: return .rejected
        case 404: return .unavailable
        default: return .transient
        }
    }

    public static func classifyClaim(_ answer: TonoAccountProtocol.Answer?) -> ClaimOutcome {
        guard let answer else { return .transient }
        switch answer.status {
        case 200..<300:
            guard let object = jsonObject(answer.body),
                  let grantedNow = object["granted_now"] as? Bool, isBoolean(object["granted_now"]),
                  let walletObject = object["wallet"] as? [String: Any],
                  let wallet = wallet(walletObject) else { return .protocolError }
            return .claimed(grantedNow: grantedNow, wallet: wallet)
        case 401: return .unauthorized
        case 403: return .rejected
        case 404: return .unavailable
        default: return .transient
        }
    }

    /// A valid §10 wallet object, or `nil`.
    static func wallet(_ object: [String: Any]) -> TonoCloudWallet? {
        guard let available = object["available_micro_credits"] as? String,
              isMicroCredits(available),
              let claimable = object["claimable"] as? Bool, isBoolean(object["claimable"]) else { return nil }
        var mode: String?
        if let raw = object["mode"] {
            guard let string = raw as? String else { return nil }
            mode = string
        }
        // §13.1: the v1 members are optional, but a present one must be right.
        guard let reserved = optionalMicroCredits(object, "reserved_micro_credits", signed: false),
              let balance = optionalMicroCredits(object, "balance_micro_credits", signed: true),
              let gift = optionalMicroCredits(object, "gift_micro_credits", signed: false),
              let paid = optionalMicroCredits(object, "paid_micro_credits", signed: false),
              let debt = optionalMicroCredits(object, "debt_micro_credits", signed: false) else { return nil }
        var canTopUp: Bool?
        if let raw = object["can_topup"] {
            guard let value = raw as? Bool, isBoolean(raw) else { return nil }
            canTopUp = value
        }
        return TonoCloudWallet(availableMicroCredits: available, claimable: claimable, mode: mode,
                               reservedMicroCredits: reserved, balanceMicroCredits: balance,
                               giftMicroCredits: gift, paidMicroCredits: paid,
                               debtMicroCredits: debt, canTopUp: canTopUp)
    }

    /// `nil` when absent; fails the whole object when present but malformed.
    private static func optionalMicroCredits(_ object: [String: Any], _ key: String,
                                             signed: Bool) -> String?? {
        guard let raw = object[key] else { return .some(nil) }
        guard let text = raw as? String, isMicroCredits(text, signed: signed) else { return nil }
        return .some(text)
    }

    /// 1…30 ASCII digits; §13.1 allows a leading `-` for `balance_micro_credits`.
    public static func isMicroCredits(_ value: String) -> Bool {
        isMicroCredits(value, signed: false)
    }

    public static func isMicroCredits(_ value: String, signed: Bool) -> Bool {
        var digits = Substring(value)
        if digits.first == "-" {
            guard signed else { return false }
            digits = digits.dropFirst()
        }
        guard !digits.isEmpty, digits.count <= microCreditsMaxDigits else { return false }
        return digits.allSatisfy { $0 >= "0" && $0 <= "9" }
    }

    /// §10: micro-credits ÷ 1 000 000, truncated to two decimals, trailing
    /// zeros and point removed, no grouping. `nil` for an invalid value.
    public static func displayCredits(_ micro: String) -> String? {
        TonoCreditFormat.amount(micro)
    }

    /// §11 rule 2.
    public static func guidance(_ condition: TonoCreditsCondition, walletClaimable: Bool?) -> Guidance {
        switch condition {
        case .notClaimed: return .claim
        case .insufficient: return .exhausted
        case .unspecified:
            guard let walletClaimable else { return .unknown }
            return walletClaimable ? .claim : .exhausted
        }
    }

    private static func jsonObject(_ body: Data) -> [String: Any]? {
        try? JSONSerialization.jsonObject(with: body) as? [String: Any]
    }

    /// `JSONSerialization` bridges JSON numbers 0/1 to `Bool`; only a JSON
    /// boolean counts.
    private static func isBoolean(_ value: Any?) -> Bool {
        guard let number = value as? NSNumber else { return false }
        return CFGetTypeID(number) == CFBooleanGetTypeID()
    }
}

/// §10: wallet read and claim over the account transport (no redirects,
/// bounded body). §5 applies: one refresh and re-send on 401
/// `credential_expired` when the token changed.
public struct TonoCloudWalletClient: Sendable {
    public let origin: URL
    private let transport: any TonoAccountTransport
    private let tokens: any TonoAccessTokenSource

    public init(origin: URL = TonoEnvironment.production.cloudOrigin,
                transport: any TonoAccountTransport,
                tokens: any TonoAccessTokenSource) {
        self.origin = origin
        self.transport = transport
        self.tokens = tokens
    }

    /// `nil` when signed out (the wallet is never read with an API key).
    public func read() async -> TonoCloudWalletProtocol.ReadOutcome? {
        guard let answer = await exchange({ TonoCloudWalletProtocol.walletRequest(origin: origin, accessToken: $0) })
        else { return nil }
        return TonoCloudWalletProtocol.classifyRead(answer.answer)
    }

    /// `nil` when signed out.
    public func claim() async -> TonoCloudWalletProtocol.ClaimOutcome? {
        guard let answer = await exchange({ TonoCloudWalletProtocol.claimRequest(origin: origin, accessToken: $0) })
        else { return nil }
        return TonoCloudWalletProtocol.classifyClaim(answer.answer)
    }

    private struct Exchanged { var answer: TonoAccountProtocol.Answer? }

    private func exchange(_ make: (String) -> URLRequest) async -> Exchanged? {
        let token: String
        do {
            guard let value = try await tokens.accessToken() else { return nil }
            token = value
        } catch {
            return Exchanged(answer: nil)
        }
        let first = try? await transport.send(make(token))
        // §5: the policy inspects the origin this client actually talks to, not the
        // production cloud, so the same refresh rule holds on the dev deployment.
        let policy = TonoCloudResponsePolicy(origins: [origin.absoluteString])
        guard let first, first.status == 401,
              policy.decide(url: origin, status: 401, headers: first.headers,
                            body: first.body) == .refreshRetry else {
            return Exchanged(answer: first)
        }
        await tokens.invalidate(accessToken: token)
        guard let fresh = try? await tokens.accessToken(), fresh != token else { return Exchanged(answer: first) }
        return Exchanged(answer: try? await transport.send(make(fresh)))
    }
}

/// Process-wide broadcast of §11 credits conditions and the §13.9 429
/// `concurrency_limit`. Posting has no side effect when nobody listens (tests, a
/// host without the credits UI). The failed request is never re-sent by any of
/// these paths.
public enum TonoCloudCreditsSignal {
    private static let state = Locked()

    /// §11: one credits condition (the ASR handshake knows only that one).
    public static func post(_ condition: TonoCreditsCondition) {
        post(.init(condition))
    }

    /// §11 + §13.9: one billing answer, including the 429 `concurrency_limit`.
    public static func post(_ notice: TonoBillingNotice) {
        for continuation in state.snapshot() { continuation.yield(notice) }
    }

    public static func conditions() -> AsyncStream<TonoBillingNotice> {
        AsyncStream { continuation in
            let id = state.add(continuation)
            continuation.onTermination = { _ in state.remove(id) }
        }
    }

    private final class Locked: @unchecked Sendable {
        private let lock = NSLock()
        private var next = 0
        private var listeners: [Int: AsyncStream<TonoBillingNotice>.Continuation] = [:]

        func add(_ continuation: AsyncStream<TonoBillingNotice>.Continuation) -> Int {
            lock.lock(); defer { lock.unlock() }
            next += 1
            listeners[next] = continuation
            return next
        }

        func remove(_ id: Int) {
            lock.lock(); defer { lock.unlock() }
            listeners[id] = nil
        }

        func snapshot() -> [AsyncStream<TonoBillingNotice>.Continuation] {
            lock.lock(); defer { lock.unlock() }
            return Array(listeners.values)
        }
    }
}
