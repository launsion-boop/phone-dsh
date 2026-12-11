// SPDX-License-Identifier: MIT
// phone-dsh SDK — PhoneDSH: top-up products and orders.
//
// spec/v1/tono-account.md §13.4. The cloud sells consumables through Apple IAP:
// the server owns the credits per product, StoreKit owns the localized price, and
// `reference_amount_fen` is never displayed. `status` is an open set, so an
// unknown value shows 处理中 instead of breaking the page (P1-4 of the review).

import Foundation

public struct TonoTopupProduct: Equatable, Sendable {
    public var sku: String
    public var storeProductID: String
    /// What the cloud credits for this product, on every storefront.
    public var creditsMicroCredits: String
    /// China storefront reference price in fen. Kept for diagnostics only.
    public var referenceAmountFen: Int
    public var currency: String

    public init(sku: String, storeProductID: String, creditsMicroCredits: String,
                referenceAmountFen: Int, currency: String) {
        self.sku = sku
        self.storeProductID = storeProductID
        self.creditsMicroCredits = creditsMicroCredits
        self.referenceAmountFen = referenceAmountFen
        self.currency = currency
    }

    public var displayCredits: String { TonoCreditFormat.amount(creditsMicroCredits) ?? "0" }
}

public struct TonoTopupProductList: Equatable, Sendable {
    public var channel: String
    public var enabled: Bool
    public var products: [TonoTopupProduct]

    public init(channel: String, enabled: Bool, products: [TonoTopupProduct]) {
        self.channel = channel
        self.enabled = enabled
        self.products = products
    }

    /// §13.4: `enabled: false`, an empty list, or zero StoreKit products is a
    /// normal unavailable state, never an error.
    public var isAvailable: Bool { enabled && !products.isEmpty }
}

public enum TonoTopupProductsProtocol {
    public static let path = "/v1/topup/products"
    public static let appleChannel = "apple_iap"

    public enum Outcome: Equatable, Sendable {
        case list(TonoTopupProductList)
        case protocolError
        case signedOut
        case unauthorized
        case rejected
        case unavailable
        case transient
    }

    public static func query(channel: String = appleChannel) -> [URLQueryItem] {
        [URLQueryItem(name: "channel", value: channel)]
    }

    public static func classify(_ outcome: TonoCloudOutcome) -> Outcome {
        switch outcome {
        case .signedOut: return .signedOut
        case .transportFailure: return .transient
        case .answer(let answer):
            switch answer.status {
            case 200:
                guard let object = answer.object(), let list = list(object) else { return .protocolError }
                return .list(list)
            case 401: return .unauthorized
            case 403: return .rejected
            case 404: return .unavailable
            default: return .transient
            }
        }
    }

    static func list(_ object: [String: Any]) -> TonoTopupProductList? {
        guard let channel = object["channel"] as? String,
              let enabled = object["enabled"] as? Bool, isBoolean(object["enabled"]),
              let rawProducts = object["products"] as? [Any] else { return nil }
        var products: [TonoTopupProduct] = []
        for raw in rawProducts {
            guard let product = product(raw) else { return nil }
            products.append(product)
        }
        return TonoTopupProductList(channel: channel, enabled: enabled, products: products)
    }

    static func product(_ raw: Any) -> TonoTopupProduct? {
        guard let object = raw as? [String: Any],
              let sku = object["sku"] as? String, TonoCloudProfile.isID(sku),
              let storeProductID = object["store_product_id"] as? String,
              !storeProductID.isEmpty, storeProductID.utf8.count <= 128,
              let credits = object["credits_micro_credits"] as? String,
              TonoCloudWalletProtocol.isMicroCredits(credits),
              TonoCreditFormat.split(credits)?.digits.contains(where: { $0 != "0" }) == true,
              let fen = object["reference_amount_fen"] as? NSNumber,
              CFGetTypeID(fen) != CFBooleanGetTypeID(), fen.intValue >= 1,
              let currency = object["currency"] as? String, !currency.isEmpty else { return nil }
        return TonoTopupProduct(sku: sku, storeProductID: storeProductID,
                                creditsMicroCredits: credits, referenceAmountFen: fen.intValue,
                                currency: currency)
    }

    static func isBoolean(_ value: Any?) -> Bool {
        guard let number = value as? NSNumber else { return false }
        return CFGetTypeID(number) == CFBooleanGetTypeID()
    }
}

public enum TonoTopupOrderStatus: Equatable, Sendable {
    case paid
    case refunded
    case revoked
    case heldForReview
    case sandboxIgnored
    /// Reserved for the later Alipay channel; shown like an unknown status.
    case created
    case closed
    case unknown(String)

    public init(raw: String) {
        switch raw {
        case "paid": self = .paid
        case "refunded": self = .refunded
        case "revoked": self = .revoked
        case "held_for_review": self = .heldForReview
        case "sandbox_ignored": self = .sandboxIgnored
        case "created": self = .created
        case "closed": self = .closed
        default: self = .unknown(raw)
        }
    }

    /// §13.4: an unrecognised status is 处理中, never an error and never 已入账.
    public var label: String {
        switch self {
        case .paid: return "已入账"
        case .refunded: return "已退款"
        case .revoked: return "已撤销"
        case .sandboxIgnored: return "未入账"
        case .heldForReview, .created, .closed, .unknown: return "处理中"
        }
    }
}

public struct TonoTopupOrder: Equatable, Sendable, Identifiable {
    public var id: String
    public var channel: String
    /// `nil` when the product is not in the server catalog (a held order).
    public var sku: String?
    public var storeProductID: String
    public var status: TonoTopupOrderStatus
    /// `Production` or `Sandbox`.
    public var environment: String
    public var creditsMicroCredits: String
    public var refundedMicroCredits: String
    public var paidCurrency: String?
    /// Apple's paid price in milli-units; never displayed as a price.
    public var paidAmountMilli: String?
    public var storeTransactionID: String
    public var createdAt: String
    public var paidAt: String?

    public var displayCredits: String { TonoCreditFormat.amount(creditsMicroCredits) ?? "0" }
    public var isSandbox: Bool { environment == "Sandbox" }
}

public struct TonoTopupOrderPage: Equatable, Sendable {
    public var orders: [TonoTopupOrder]
    public var nextCursor: String?
}

public enum TonoTopupOrdersProtocol {
    public static let path = "/v1/topup/orders"
    public static let defaultLimit = 20
    public static let maximumLimit = 100

    public enum Outcome: Equatable, Sendable {
        case page(TonoTopupOrderPage)
        case invalidCursor
        case protocolError
        case signedOut
        case unauthorized
        case rejected
        case transient
    }

    public enum OrderOutcome: Equatable, Sendable {
        case order(TonoTopupOrder)
        case notFound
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

    public static func detailPath(orderID: String) -> String { "\(path)/\(orderID)" }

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
                return TonoCloudErrorBody.parse(answer)?.code == TonoCloudClientErrorCode.invalidCursor
                    ? .invalidCursor : .protocolError
            case 401: return .unauthorized
            case 403: return .rejected
            default: return .transient
            }
        }
    }

    public static func classifyOrder(_ outcome: TonoCloudOutcome) -> OrderOutcome {
        switch outcome {
        case .signedOut: return .signedOut
        case .transportFailure: return .transient
        case .answer(let answer):
            switch answer.status {
            case 200:
                guard let object = answer.object(), let order = order(object) else { return .protocolError }
                return .order(order)
            case 401: return .unauthorized
            case 403: return .rejected
            case 404: return .notFound
            default: return .transient
            }
        }
    }

    static func page(_ object: [String: Any]) -> TonoTopupOrderPage? {
        guard let data = object["data"] as? [Any] else { return nil }
        var nextCursor: String?
        if let raw = object["next_cursor"] {
            if raw is NSNull { nextCursor = nil }
            else if let value = raw as? String { nextCursor = value }
            else { return nil }
        }
        var orders: [TonoTopupOrder] = []
        for raw in data {
            guard let item = order(raw) else { return nil }
            orders.append(item)
        }
        return TonoTopupOrderPage(orders: orders, nextCursor: nextCursor)
    }

    static func order(_ raw: Any) -> TonoTopupOrder? {
        guard let object = raw as? [String: Any],
              let id = object["id"] as? String, TonoCloudProfile.isID(id),
              let channel = object["channel"] as? String, !channel.isEmpty,
              let storeProductID = object["store_product_id"] as? String,
              let statusRaw = object["status"] as? String,
              let environment = object["environment"] as? String,
              environment == "Production" || environment == "Sandbox",
              let credits = object["credits_micro_credits"] as? String,
              TonoCloudWalletProtocol.isMicroCredits(credits),
              let refunded = object["refunded_micro_credits"] as? String,
              TonoCloudWalletProtocol.isMicroCredits(refunded),
              let transactionID = object["store_transaction_id"] as? String,
              TonoCloudProfile.isID(transactionID),
              let createdAt = object["created_at"] as? String, !createdAt.isEmpty else { return nil }
        var sku: String?
        if let rawSKU = object["sku"], !(rawSKU is NSNull) {
            guard let value = rawSKU as? String, TonoCloudProfile.isID(value) else { return nil }
            sku = value
        }
        var currency: String?
        if let rawCurrency = object["paid_currency"], !(rawCurrency is NSNull) {
            guard let value = rawCurrency as? String, !value.isEmpty, value.utf8.count <= 3 else { return nil }
            currency = value
        }
        var amountMilli: String?
        if let rawAmount = object["paid_amount_milli"], !(rawAmount is NSNull) {
            guard let value = rawAmount as? String, !value.isEmpty,
                  value.utf8.count <= 20, value.allSatisfy({ $0 >= "0" && $0 <= "9" }) else { return nil }
            amountMilli = value
        }
        var paidAt: String?
        if let rawPaidAt = object["paid_at"], !(rawPaidAt is NSNull) {
            guard let value = rawPaidAt as? String, !value.isEmpty else { return nil }
            paidAt = value
        }
        return TonoTopupOrder(id: id, channel: channel, sku: sku, storeProductID: storeProductID,
                              status: TonoTopupOrderStatus(raw: statusRaw), environment: environment,
                              creditsMicroCredits: credits, refundedMicroCredits: refunded,
                              paidCurrency: currency, paidAmountMilli: amountMilli,
                              storeTransactionID: transactionID, createdAt: createdAt, paidAt: paidAt)
    }
}

/// `GET /v1/topup/orders/{id}` — one order, re-read by the detail sheet so a
/// status that changed on the server (a refund, a manual review finishing) shows
/// without reloading the whole page. spec/v1/tono-account.md §13.4.
public enum TonoTopupOrderDetailProtocol {
    public static let ordersPath = TonoTopupOrdersProtocol.path
    /// One order id is one path segment: the same `Id` grammar the payload uses
    /// (`[A-Za-z0-9._:-]{1,128}`), so no `/`, whitespace, control character or
    /// `..` can ever reach the URL.
    public static func path(orderID: String) -> String? {
        guard TonoCloudProfile.isID(orderID), orderID != ".", orderID != ".." else { return nil }
        return "\(TonoTopupOrdersProtocol.path)/\(orderID)"
    }

    public enum Outcome: Equatable, Sendable {
        case order(TonoTopupOrder)
        /// §13.4: another account's order; not retried.
        case notFound
        case protocolError
        case signedOut
        case unauthorized
        case rejected
        case transient
    }

    /// §13.4. The cloud answers a bare order object; a `{"order": {...}}`
    /// wrapper is accepted as a fallback because both are one clean object
    /// decode of the same fields, never a made-up shape.
    public static func classify(_ outcome: TonoCloudOutcome) -> Outcome {
        switch outcome {
        case .signedOut: return .signedOut
        case .transportFailure: return .transient
        case .answer(let answer):
            switch answer.status {
            case 200:
                guard let object = answer.object() else { return .protocolError }
                if let order = TonoTopupOrdersProtocol.order(object) { return .order(order) }
                if let wrapped = object["order"] as? [String: Any],
                   let order = TonoTopupOrdersProtocol.order(wrapped) { return .order(order) }
                return .protocolError
            case 401: return .unauthorized
            case 403: return .rejected
            case 404: return .notFound
            default: return .transient
            }
        }
    }
}
