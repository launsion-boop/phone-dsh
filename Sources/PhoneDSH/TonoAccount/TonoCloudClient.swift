// SPDX-License-Identifier: MIT
// phone-dsh SDK — PhoneDSH: one authenticated call shape for the cloud's v1 routes.
//
// spec/v1/tono-account.md §5, §12–§13. Every wallet-topup v1 route is a Bearer call
// on the deployment's cloud origin with the same rules: no redirect, a bounded
// body, at most one refresh-and-resend on 401, and the answer's `X-Request-Id`
// preserved for support. The exchange is a value (`TonoCloudOutcome`) so the
// classifiers — and the `finish()` whitelist — can be judged without I/O.

import Foundation

/// Lowercased header names, exactly the bytes the cloud sent.
public struct TonoCloudAnswer: Sendable, Equatable {
    public var status: Int
    public var headers: [String: String]
    public var body: Data
    /// True when the body exceeded the read limit and was dropped: the answer is
    /// then unreadable by design, so nothing may be decided from it.
    public var bodyTruncated: Bool

    public init(status: Int, headers: [String: String], body: Data, bodyTruncated: Bool = false) {
        self.status = status
        self.headers = headers.mapKeys { $0.lowercased() }
        self.body = body
        self.bodyTruncated = bodyTruncated
    }

    public var requestID: String? { header("x-request-id") }

    public func header(_ name: String) -> String? {
        headers[name.lowercased()]
    }

    /// A complete, non-truncated JSON object body, or `nil`.
    public func object() -> [String: Any]? {
        guard !bodyTruncated, body.count <= TonoCloudClient.maximumBodyBytes,
              let value = try? JSONSerialization.jsonObject(with: body) as? [String: Any] else { return nil }
        return value
    }
}

/// What one call produced. `signedOut` never sends a request at all.
public enum TonoCloudOutcome: Sendable, Equatable {
    case signedOut
    case answer(TonoCloudAnswer)
    case transportFailure

    public var answer: TonoCloudAnswer? {
        if case .answer(let answer) = self { return answer }
        return nil
    }

    public var requestID: String? { answer?.requestID }
}

/// The cloud's `{"error": {"type", "code", "message", "request_id"}}` body.
public struct TonoCloudErrorBody: Sendable, Equatable {
    public var type: String?
    public var code: String?
    public var message: String?
    public var requestID: String?

    public init(type: String? = nil, code: String? = nil, message: String? = nil, requestID: String? = nil) {
        self.type = type
        self.code = code
        self.message = message
        self.requestID = requestID
    }

    public static func parse(_ answer: TonoCloudAnswer?) -> TonoCloudErrorBody? {
        guard let object = answer?.object(), let error = object["error"] as? [String: Any] else { return nil }
        return TonoCloudErrorBody(type: error["type"] as? String,
                                  code: error["code"] as? String,
                                  message: error["message"] as? String,
                                  requestID: error["request_id"] as? String ?? answer?.requestID)
    }
}

public enum TonoCloudClientErrorCode {
    public static let invalidRequest = "invalid_request"
    public static let invalidCursor = "invalid_cursor"
    public static let invalidTransaction = "invalid_transaction"
    public static let requestTooLarge = "request_too_large"
    public static let rangeTooLarge = "range_too_large"
    public static let notFound = "not_found"
    public static let channelUnavailable = "channel_unavailable"
    public static let concurrencyLimit = "concurrency_limit"
    public static let credentialNotAllowed = "credential_not_allowed"
    public static let clientNotAllowed = "client_not_allowed"
    public static let insufficientCredits = "insufficient_credits"
    public static let creditsNotClaimed = "credits_not_claimed"
}

/// One authenticated call to the current deployment's cloud (§5, §12, §13).
public struct TonoCloudClient: Sendable {
    /// At most this many body bytes are kept; a longer body is unreadable.
    public static let maximumBodyBytes = 64 * 1024

    public let origin: URL
    private let transport: any TonoAccountTransport
    private let tokens: any TonoAccessTokenSource

    public init(origin: URL, transport: any TonoAccountTransport, tokens: any TonoAccessTokenSource) {
        self.origin = origin
        self.transport = transport
        self.tokens = tokens
    }

    public func get(_ path: String, query: [URLQueryItem] = []) async -> TonoCloudOutcome {
        await exchange(method: "GET", path: path, query: query, body: nil)
    }

    public func postJSON(_ path: String, object: [String: Any]? = nil) async -> TonoCloudOutcome {
        let body: Data? = object.flatMap {
            try? JSONSerialization.data(withJSONObject: $0, options: [.sortedKeys, .withoutEscapingSlashes])
        }
        return await exchange(method: "POST", path: path, query: [], body: body ?? Data())
    }

    public func exchange(method: String, path: String, query: [URLQueryItem], body: Data?) async -> TonoCloudOutcome {
        let token: String
        do {
            guard let value = try await tokens.accessToken() else { return .signedOut }
            token = value
        } catch {
            return .transportFailure
        }
        let first = await send(method: method, path: path, query: query, body: body, token: token)
        // §2.6/§5: one refresh and one re-send on 401, only when the credential changed.
        guard first?.status == 401 else { return first.map(TonoCloudOutcome.answer) ?? .transportFailure }
        await tokens.invalidate(accessToken: token)
        guard let fresh = try? await tokens.accessToken(), fresh != token else {
            return .answer(first!)
        }
        let second = await send(method: method, path: path, query: query, body: body, token: fresh)
        return second.map(TonoCloudOutcome.answer) ?? .transportFailure
    }

    /// One `GET /v1/me` on the cloud origin: the service's own `account_id`.
    public func accountID() async -> TonoCloudProfile.Outcome {
        TonoCloudProfile.classify(await get(TonoCloudProfile.path))
    }

    private func send(method: String, path: String, query: [URLQueryItem],
                      body: Data?, token: String) async -> TonoCloudAnswer? {
        guard let answer = try? await transport.send(Self.request(origin: origin, method: method, path: path,
                                                                  query: query, body: body, token: token))
        else { return nil }
        if answer.body.count > Self.maximumBodyBytes {
            return TonoCloudAnswer(status: answer.status, headers: answer.headers, body: Data(),
                                   bodyTruncated: true)
        }
        return TonoCloudAnswer(status: answer.status, headers: answer.headers, body: answer.body)
    }

    static func request(origin: URL, method: String, path: String, query: [URLQueryItem],
                        body: Data?, token: String) -> URLRequest {
        var components = URLComponents(url: origin.appendingPathComponent(String(path.dropFirst())),
                                       resolvingAgainstBaseURL: false)!
        if !query.isEmpty { components.queryItems = query }
        var request = URLRequest(url: components.url!)
        request.httpMethod = method
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        if let body {
            request.setValue("application/json", forHTTPHeaderField: "Content-Type")
            request.httpBody = body
        }
        return request
    }
}

/// `GET /v1/me` — the phone DSH cloud's `account_id`, which is what support asks
/// for; it is a different service and a different id from the account service's
/// own `GET /v1/me` (§2.4 of the handoff).
public enum TonoCloudProfile {
    public static let path = "/v1/me"

    public enum Outcome: Equatable, Sendable {
        case account(String)
        case signedOut
        case protocolError
        case unauthorized
        case rejected
        case unavailable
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
                      let id = object["account_id"] as? String, isID(id) else { return .protocolError }
                return .account(id)
            case 401: return .unauthorized
            case 403: return .rejected
            case 404: return .unavailable
            default: return .transient
            }
        }
    }

    /// Baseline `Id`: `[A-Za-z0-9._:-]{1,128}`.
    public static func isID(_ value: String) -> Bool {
        let bytes = value.utf8
        guard !bytes.isEmpty, bytes.count <= 128 else { return false }
        return bytes.allSatisfy { byte in
            (byte >= 0x30 && byte <= 0x39) || (byte >= 0x41 && byte <= 0x5A)
                || (byte >= 0x61 && byte <= 0x7A) || byte == 0x2E || byte == 0x5F
                || byte == 0x3A || byte == 0x2D
        }
    }
}

extension Dictionary {
    func mapKeys(_ transform: (Key) -> Key) -> [Key: Value] {
        var out: [Key: Value] = [:]
        out.reserveCapacity(count)
        for (key, value) in self { out[transform(key)] = value }
        return out
    }
}
