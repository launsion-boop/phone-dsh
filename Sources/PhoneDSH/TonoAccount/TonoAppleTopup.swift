// SPDX-License-Identifier: MIT
// phone-dsh SDK — PhoneDSH: Apple transaction reporting and the `finish()` whitelist.
//
// spec/v1/tono-account.md §13.5–§13.7. `Transaction.finish()` permanently drops a
// paid transaction from StoreKit's queue, so the decision to call it is a pure
// allow-list here: a 200 whose body carries a **known** `result`, or a 400 whose
// `error.code` is `invalid_transaction`. Everything else — a captive portal's HTML
// 200, an unknown result from a newer cloud, a 413 that never reached signature
// verification, 403, a second 401, 429/5xx/transport errors — leaves the
// transaction in the queue and is re-reported later. P0-1 of the mobile review.

import Foundation
import os

public enum TonoAppleTopupResult: Equatable, Sendable {
    case credited
    case alreadyCredited
    case creditedToOtherAccount
    case heldForReview
    case sandboxIgnored
    case revoked
    /// An open-set value this build does not know; it is never `finish()`ed.
    case unknown(String)

    public init(raw: String) {
        switch raw {
        case "credited": self = .credited
        case "already_credited": self = .alreadyCredited
        case "credited_to_other_account": self = .creditedToOtherAccount
        case "held_for_review": self = .heldForReview
        case "sandbox_ignored": self = .sandboxIgnored
        case "revoked": self = .revoked
        default: self = .unknown(raw)
        }
    }

    public var raw: String? {
        switch self {
        case .credited: return "credited"
        case .alreadyCredited: return "already_credited"
        case .creditedToOtherAccount: return "credited_to_other_account"
        case .heldForReview: return "held_for_review"
        case .sandboxIgnored: return "sandbox_ignored"
        case .revoked: return "revoked"
        case .unknown: return nil
        }
    }

    public var isKnown: Bool { raw != nil }

    /// §13.7 texts.
    public var text: String {
        switch self {
        case .credited: return "充值成功"
        case .alreadyCredited: return "已到账（重复上报，正常）"
        case .creditedToOtherAccount: return "这笔购买已充到别的账号"
        case .heldForReview: return "充值正在人工确认，可联系客服"
        case .sandboxIgnored: return "测试购买未入账"
        case .revoked: return "这笔购买已被退款或撤销，未入账"
        case .unknown: return "处理中，稍后可在充值记录里查看"
        }
    }

    /// These two need the transaction id and the account id in the message.
    public var needsSupportDetails: Bool {
        self == .heldForReview
    }
}

/// The decoded 200 body of one report.
public struct TonoAppleTransactionAnswer: Equatable, Sendable {
    public var result: TonoAppleTopupResult
    /// Present when the body carried a wallet that decodes; refreshed by the caller.
    public var wallet: TonoCloudWallet?
    public var orderID: String?
}

public enum TonoAppleTopupFinishPolicy {
    public static let path = "/v1/topup/apple/transactions"
    /// The cloud's `signed_transaction_info` limit (`request_too_large` above it).
    public static let maximumJWSBytes = 16_384

    /// Why a transaction is **not** finished. Every case is retried by the caller
    /// or by the next launch's sweep; none of them drops the transaction.
    public enum Failure: Equatable, Sendable {
        case notSignedIn
        case invalidRequest
        case unreadableBody
        case unknownResult(String)
        case forbidden
        case payloadTooLarge
        case unexpectedStatus(Int)
    }

    public enum Decision: Equatable, Sendable {
        /// `nil` payload means the 400 `invalid_transaction` answer: the server has
        /// recorded the transaction id for support.
        case finish(TonoAppleTransactionAnswer?)
        /// 401 after the one refresh and re-send: ask the person to sign in again.
        case reauthenticate
        case retry(afterSeconds: Int?)
        case hold(Failure)
    }

    public struct Verdict: Equatable, Sendable {
        public var decision: Decision
        public var httpStatus: Int?
        public var requestID: String?
        public var errorCode: String?

        public var finishes: Bool {
            if case .finish = decision { return true }
            return false
        }
    }

    public static func decide(_ outcome: TonoCloudOutcome) -> Verdict {
        switch outcome {
        case .signedOut:
            return Verdict(decision: .hold(.notSignedIn))
        case .transportFailure:
            return Verdict(decision: .retry(afterSeconds: nil))
        case .answer(let answer):
            // §13.6: keep the answer's `X-Request-Id`. A 400/403/503 body carries its
            // own `error.request_id`; either one is enough for support.
            let requestID = answer.requestID ?? TonoCloudErrorBody.parse(answer)?.requestID
            switch answer.status {
            case 200:
                guard let object = answer.object(),
                      let raw = object["result"] as? String else {
                    return Verdict(decision: .hold(.unreadableBody), httpStatus: 200, requestID: requestID)
                }
                let result = TonoAppleTopupResult(raw: raw)
                guard result.isKnown else {
                    return Verdict(decision: .hold(.unknownResult(raw)), httpStatus: 200,
                                   requestID: requestID, errorCode: raw)
                }
                return Verdict(decision: .finish(decoded(body: object, result: result)),
                               httpStatus: 200, requestID: requestID)
            case 400:
                let code = TonoCloudErrorBody.parse(answer)?.code
                if code == TonoCloudClientErrorCode.invalidTransaction {
                    return Verdict(decision: .finish(nil), httpStatus: 400,
                                   requestID: requestID, errorCode: code)
                }
                return Verdict(decision: .hold(.invalidRequest), httpStatus: 400,
                               requestID: requestID, errorCode: code)
            case 401:
                return Verdict(decision: .reauthenticate, httpStatus: 401, requestID: requestID)
            case 403:
                return Verdict(decision: .hold(.forbidden), httpStatus: 403, requestID: requestID,
                               errorCode: TonoCloudErrorBody.parse(answer)?.code)
            case 413:
                return Verdict(decision: .hold(.payloadTooLarge), httpStatus: 413, requestID: requestID,
                               errorCode: TonoCloudErrorBody.parse(answer)?.code)
            case 429:
                return Verdict(decision: .retry(afterSeconds: retryAfter(answer)), httpStatus: 429,
                               requestID: requestID, errorCode: TonoCloudErrorBody.parse(answer)?.code)
            case 500...599:
                return Verdict(decision: .retry(afterSeconds: retryAfter(answer)), httpStatus: answer.status,
                               requestID: requestID, errorCode: TonoCloudErrorBody.parse(answer)?.code)
            default:
                return Verdict(decision: .hold(.unexpectedStatus(answer.status)), httpStatus: answer.status,
                               requestID: requestID, errorCode: TonoCloudErrorBody.parse(answer)?.code)
            }
        }
    }

    /// The report body; `nil` when the JWS is empty or over the cloud's limit —
    /// sending it anyway would earn a 413, which is never `finish()`ed.
    public static func requestBody(jws: String) -> [String: Any]? {
        let bytes = jws.utf8.count
        guard bytes >= 1, bytes <= maximumJWSBytes else { return nil }
        return ["signed_transaction_info": jws]
    }

    static func decoded(body: [String: Any], result: TonoAppleTopupResult) -> TonoAppleTransactionAnswer {
        // §13.6: the known `result` is the whitelist condition. A wallet or an
        // order that does not decode is not allowed to block the finish, so both
        // are best effort.
        let wallet = (body["wallet"] as? [String: Any]).flatMap(TonoCloudWalletProtocol.wallet)
        var orderID: String?
        if let order = body["order"] as? [String: Any], let id = order["id"] as? String,
           TonoCloudProfile.isID(id) {
            orderID = id
        }
        return TonoAppleTransactionAnswer(result: result, wallet: wallet, orderID: orderID)
    }

    /// `Retry-After` as whole seconds, `nil` when absent or unusable.
    static func retryAfter(_ answer: TonoCloudAnswer) -> Int? {
        guard let raw = answer.header("retry-after") else { return nil }
        let trimmed = raw.trimmingCharacters(in: .whitespaces)
        guard !trimmed.isEmpty, trimmed.utf8.count <= 6,
              trimmed.allSatisfy({ $0 >= "0" && $0 <= "9" }), let seconds = Int(trimmed) else { return nil }
        return seconds
    }
}

/// §13.5 backoff: a `Retry-After` wins, otherwise 2/4/8/16 seconds, capped at 60.
public enum TonoAppleTopupRetryPolicy {
    public static let maximumAttempts = 4
    public static let capSeconds = 60

    public static func delaySeconds(attempt: Int, retryAfter: Int?) -> Int {
        if let retryAfter { return min(max(retryAfter, 1), capSeconds * 2) }
        let exponent = max(attempt, 1)
        let value = exponent >= 6 ? capSeconds : Int(pow(2.0, Double(exponent)))
        return min(max(value, 1), capSeconds)
    }
}

/// The in-flight set that makes the three StoreKit sources serial per
/// `transaction.id` (§13.5): `purchase()`, `Transaction.updates` and the
/// `Transaction.unfinished` sweep can deliver the same transaction at once, and a
/// second POST would otherwise race the first.
public actor TonoAppleTopupReporter {
    public struct Dependencies: Sendable {
        /// Must answer the *current* session, so a background delivery while
        /// signed out can be dropped without a prompt.
        public var isSignedIn: @Sendable () async -> Bool
        public var report: @Sendable (String) async -> TonoCloudOutcome
        public var finish: @Sendable (String) async -> Void

        public init(isSignedIn: @escaping @Sendable () async -> Bool,
                    report: @escaping @Sendable (String) async -> TonoCloudOutcome,
                    finish: @escaping @Sendable (String) async -> Void) {
            self.isSignedIn = isSignedIn
            self.report = report
            self.finish = finish
        }
    }

    public struct Report: Equatable, Sendable {
        public var transactionID: String
        public var verdict: TonoAppleTopupFinishPolicy.Verdict
        public var finished: Bool
    }

    public enum Outcome: Equatable, Sendable {
        case report(Report)
        /// The same id is already being reported; nothing was sent.
        case alreadyInFlight
        /// Signed out: nothing was sent, nothing was finished.
        case signedOut
        /// The JWS is empty or over 16 KiB, so no request was made.
        case unverifiablePayload
    }

    private let dependencies: Dependencies
    private var inFlight: Set<String> = []
    private var finishedTransactions: Set<String> = []

    public init(dependencies: Dependencies) {
        self.dependencies = dependencies
    }

    /// Ids currently being reported (test and diagnostics seam).
    public var inFlightIDs: [String] { inFlight.sorted() }

    public func submit(transactionID: String, jws: String) async -> Outcome {
        guard TonoAppleTopupFinishPolicy.requestBody(jws: jws) != nil else { return .unverifiablePayload }
        guard await dependencies.isSignedIn() else { return .signedOut }
        guard !inFlight.contains(transactionID) else { return .alreadyInFlight }
        inFlight.insert(transactionID)
        defer { inFlight.remove(transactionID) }

        let verdict = TonoAppleTopupFinishPolicy.decide(await dependencies.report(jws))
        var finished = false
        if verdict.finishes && !finishedTransactions.contains(transactionID) {
            await dependencies.finish(transactionID)
            finishedTransactions.insert(transactionID)
            finished = true
        }
        return .report(Report(transactionID: transactionID, verdict: verdict, finished: finished))
    }

    /// A fresh launch starts with an empty set: StoreKit re-delivers what was
    /// never finished, and the server is idempotent per `transactionId`.
    public func resetFinished() {
        finishedTransactions.removeAll()
    }
}

/// §13.4: one `app_account_token` per account, cached per `(environment, account)`
/// so switching deployment or signing into another account never reuses it.
public final class TonoAppleAccountTokenCache: @unchecked Sendable {
    public struct Key: Hashable, Sendable {
        public var environment: String
        public var accountID: String

        public init(environment: String, accountID: String) {
            self.environment = environment
            self.accountID = accountID
        }
    }

    private let lock = OSAllocatedUnfairLock<[Key: String]>(initialState: [:])

    public init() {}

    public func token(environment: String, accountID: String) -> String? {
        lock.withLock { $0[Key(environment: environment, accountID: accountID)] }
    }

    public func store(_ token: String, environment: String, accountID: String) {
        lock.withLock { $0[Key(environment: environment, accountID: accountID)] = token }
    }

    /// Drops one environment (a switch) or everything (sign-out, `session_ended`).
    public func invalidate(environment: String? = nil) {
        lock.withLock { values in
            guard let environment else { return values.removeAll() }
            values = values.filter { $0.key.environment != environment }
        }
    }

    /// A lowercase UUID, the only shape the cloud issues (`§8.2` of the contract).
    public static func isValid(_ token: String) -> Bool {
        let parts = token.split(separator: "-", omittingEmptySubsequences: false)
        guard parts.count == 5, parts.map(\.count) == [8, 4, 4, 4, 12] else { return false }
        return token.utf8.allSatisfy { byte in
            (byte >= 0x30 && byte <= 0x39) || (byte >= 0x61 && byte <= 0x66) || byte == 0x2D
        }
    }
}

public enum TonoAppleAccountTokenProtocol {
    public static let path = "/v1/topup/apple/account-token"

    public enum Outcome: Equatable, Sendable {
        case token(String)
        case protocolError
        case signedOut
        case unauthorized
        case rejected
        case transient
    }

    public static func classify(_ outcome: TonoCloudOutcome) -> Outcome {
        switch outcome {
        case .signedOut: return .signedOut
        case .transportFailure: return .transient
        case .answer(let answer):
            switch answer.status {
            case 200:
                guard let object = answer.object(),
                      let token = object["app_account_token"] as? String,
                      TonoAppleAccountTokenCache.isValid(token) else { return .protocolError }
                return .token(token)
            case 401: return .unauthorized
            case 403: return .rejected
            default: return .transient
            }
        }
    }
}
