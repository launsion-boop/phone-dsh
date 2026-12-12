// SPDX-License-Identifier: MIT
// phone-dsh SDK — PhoneDSH: the credit ledger page.
//
// spec/v1/tono-account.md §13.3. `GET /v1/wallet/ledger` lists everything that
// changed the balance except usage, newest first, pages keyed by `next_cursor`.
// `kind` is an open set on the wire (P1-4 of the mobile review), so an unknown
// value renders 其他变动 instead of failing the page — a newer cloud must never
// make an older app's ledger unreadable.

import Foundation

public enum TonoLedgerKind: Equatable, Sendable {
    case claim
    case grant
    case purchase
    case refund
    case refundReversed
    case adjust
    case unknown(String)

    public init(raw: String) {
        switch raw {
        case "claim": self = .claim
        case "grant": self = .grant
        case "purchase": self = .purchase
        case "refund": self = .refund
        case "refund_reversed": self = .refundReversed
        case "adjust": self = .adjust
        default: self = .unknown(raw)
        }
    }

    /// The raw value, or `nil` for an unrecognised `kind`.
    public var raw: String? {
        switch self {
        case .claim: return "claim"
        case .grant: return "grant"
        case .purchase: return "purchase"
        case .refund: return "refund"
        case .refundReversed: return "refund_reversed"
        case .adjust: return "adjust"
        case .unknown: return nil
        }
    }

    public var label: String {
        switch self {
        case .claim: return "领取"
        case .grant: return "赠送"
        case .purchase: return "充值"
        case .refund: return "退款扣回"
        case .refundReversed: return "退款撤销"
        case .adjust: return "调整"
        case .unknown: return "其他变动"
        }
    }
}

public struct TonoLedgerEntry: Equatable, Sendable {
    public var id: String
    public var occurredAt: String
    public var occurredAtDate: Date?
    public var kind: TonoLedgerKind
    /// Signed micro-credits, non-zero on the wire.
    public var deltaMicroCredits: String
    /// `gift`, `paid`, or `nil` (a refund or adjustment that removed no lot).
    public var lotKind: String?
    public var orderID: String?

    public var displayDelta: String { TonoCreditFormat.delta(deltaMicroCredits) ?? deltaMicroCredits }
}

public struct TonoLedgerPage: Equatable, Sendable {
    public var entries: [TonoLedgerEntry]
    /// `nil` means this is the last page.
    public var nextCursor: String?
}

public enum TonoLedgerProtocol {
    public static let path = "/v1/wallet/ledger"
    public static let defaultLimit = 50
    public static let maximumLimit = 100

    public enum Outcome: Equatable, Sendable {
        case page(TonoLedgerPage)
        case invalidCursor
        case protocolError
        case signedOut
        case unauthorized
        case rejected
        case transient
    }

    public static func request(limit: Int = defaultLimit, cursor: String? = nil) -> [URLQueryItem] {
        var items = [URLQueryItem(name: "limit", value: String(min(max(limit, 1), maximumLimit)))]
        if let cursor, !cursor.isEmpty { items.append(URLQueryItem(name: "cursor", value: cursor)) }
        return items
    }

    public static func classify(_ outcome: TonoCloudOutcome) -> Outcome {
        switch outcome {
        case .signedOut: return .signedOut
        case .transportFailure: return .transient
        case .answer(let answer):
            switch answer.status {
            case 200:
                guard let object = answer.object(), let page = page(object) else { return .protocolError }
                return .page(page)
            case 400:
                let code = TonoCloudErrorBody.parse(answer)?.code
                return code == TonoCloudClientErrorCode.invalidCursor ? .invalidCursor : .protocolError
            case 401: return .unauthorized
            case 403: return .rejected
            case 404: return .protocolError
            default: return .transient
            }
        }
    }

    static func page(_ object: [String: Any]) -> TonoLedgerPage? {
        guard let data = object["data"] as? [Any] else { return nil }
        var nextCursor: String?
        if let raw = object["next_cursor"] {
            if raw is NSNull { nextCursor = nil }
            else if let value = raw as? String { nextCursor = value }
            else { return nil }
        }
        var entries: [TonoLedgerEntry] = []
        entries.reserveCapacity(data.count)
        for item in data {
            guard let entry = entry(item) else { return nil }
            entries.append(entry)
        }
        return TonoLedgerPage(entries: entries, nextCursor: nextCursor)
    }

    static func entry(_ raw: Any) -> TonoLedgerEntry? {
        guard let object = raw as? [String: Any],
              let id = object["id"] as? String, TonoCloudProfile.isID(id),
              let occurredAt = object["occurred_at"] as? String, isDate(occurredAt),
              let kind = object["kind"] as? String,
              let delta = object["delta_micro_credits"] as? String,
              TonoCloudWalletProtocol.isMicroCredits(delta, signed: true),
              // `NonZeroMicroCredits`: the wire never sends an all-zero delta.
              TonoCreditFormat.split(delta)?.digits.contains(where: { $0 != "0" }) == true else { return nil }
        var lotKind: String?
        if let rawLot = object["lot_kind"], !(rawLot is NSNull) {
            guard let value = rawLot as? String, value == "gift" || value == "paid" else { return nil }
            lotKind = value
        }
        var orderID: String?
        if let rawOrder = object["order_id"], !(rawOrder is NSNull) {
            guard let value = rawOrder as? String, TonoCloudProfile.isID(value) else { return nil }
            orderID = value
        }
        return TonoLedgerEntry(id: id, occurredAt: occurredAt, occurredAtDate: parseDate(occurredAt),
                               kind: TonoLedgerKind(raw: kind), deltaMicroCredits: delta,
                               lotKind: lotKind, orderID: orderID)
    }

    /// `YYYY-MM-DDTHH:MM:SS(.fff)?(Z|±HH:MM)`; the text is kept even when it does
    /// not parse, because a timestamp is never the reason to lose a ledger row.
    static func isDate(_ raw: String) -> Bool {
        raw.utf8.count >= 20 && raw.utf8.count <= 40 && raw.contains("T")
    }

    static func parseDate(_ raw: String) -> Date? {
        let formatter = ISO8601DateFormatter()
        formatter.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        if let value = formatter.date(from: raw) { return value }
        formatter.formatOptions = [.withInternetDateTime]
        return formatter.date(from: raw)
    }
}
