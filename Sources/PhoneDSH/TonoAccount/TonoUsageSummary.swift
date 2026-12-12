// SPDX-License-Identifier: MIT
// phone-dsh SDK — PhoneDSH: the daily usage summary.
//
// spec/v1/tono-account.md §13.8. `GET /v1/usage/summary` sums `charged` per local
// day and route. Two rules are client-side and pure: a window longer than 92 days
// is refused before the request instead of being silently truncated, and today's
// bucket — which the cloud keeps reconciling — is never cached.

import Foundation

public struct TonoUsageRoute: Equatable, Sendable {
    public var route: String
    public var count: Int
    public var chargedMicroCredits: String
    /// Baseline `UsageEvent.quantity` buckets (`input_tokens`, `characters`, …).
    public var quantity: [String: Int]

    public init(route: String, count: Int, chargedMicroCredits: String, quantity: [String: Int]) {
        self.route = route
        self.count = count
        self.chargedMicroCredits = chargedMicroCredits
        self.quantity = quantity
    }

    public var displayCharged: String { TonoCreditFormat.amount(chargedMicroCredits) ?? "0" }
}

public struct TonoUsageDay: Equatable, Sendable {
    public var date: String
    public var chargedMicroCredits: String
    public var routes: [TonoUsageRoute]

    public init(date: String, chargedMicroCredits: String, routes: [TonoUsageRoute]) {
        self.date = date
        self.chargedMicroCredits = chargedMicroCredits
        self.routes = routes
    }

    public var displayCharged: String { TonoCreditFormat.amount(chargedMicroCredits) ?? "0" }
}

public struct TonoUsageSummary: Equatable, Sendable {
    public var since: String
    public var until: String
    public var timeZone: String
    public var priceVersions: [String]
    /// Newest first; a day without usage is absent from the answer.
    public var days: [TonoUsageDay]

    public init(since: String, until: String, timeZone: String,
                priceVersions: [String], days: [TonoUsageDay]) {
        self.since = since
        self.until = until
        self.timeZone = timeZone
        self.priceVersions = priceVersions
        self.days = days
    }

    public var isEmpty: Bool { days.isEmpty }

    public var totalMicroCredits: String {
        TonoCreditFormat.sum(days.map(\.chargedMicroCredits)) ?? "0"
    }

    public var displayTotal: String { TonoCreditFormat.amount(totalMicroCredits) ?? "0" }

    /// §13.8: an answer that carries today's bucket may change, so it is shown but
    /// never kept.
    public func cacheable(today: String) -> Bool {
        !days.contains { $0.date == today }
    }
}

public enum TonoUsageProtocol {
    public static let path = "/v1/usage/summary"
    public static let maxDays = 92
    public static let defaultDays = 30
    public static let defaultTimeZone = "Asia/Shanghai"

    /// One resolved request window; `days` is inclusive of both ends.
    public struct Window: Equatable, Sendable {
        public var since: String
        public var until: String
        public var timeZone: String
        public var days: Int

        public var query: [URLQueryItem] {
            [URLQueryItem(name: "since", value: since),
             URLQueryItem(name: "until", value: until),
             URLQueryItem(name: "tz", value: timeZone)]
        }
    }

    public enum WindowOutcome: Equatable, Sendable {
        case window(Window)
        case invalidDate
        case invalidTimeZone
        case invalidRange
        case rangeTooLarge
    }

    public enum Outcome: Equatable, Sendable {
        case summary(TonoUsageSummary)
        case rangeTooLarge
        case invalidRequest
        case protocolError
        case signedOut
        case unauthorized
        case rejected
        case transient
    }

    /// §13.8: the default window is the last 30 days *including* `today`, and a
    /// window wider than 92 days is refused here, before the request.
    public static func window(since: String? = nil,
                              until: String? = nil,
                              timeZone: String = defaultTimeZone,
                              today: String) -> WindowOutcome {
        guard let validTimeZone = isValidTimeZone(timeZone) else { return .invalidTimeZone }
        guard dayIndex(today) != nil else { return .invalidDate }
        let untilText = until ?? today
        guard let untilIndex = dayIndex(untilText) else { return .invalidDate }
        let sinceText: String
        let sinceIndex: Int
        if let since {
            guard let index = dayIndex(since) else { return .invalidDate }
            sinceText = since
            sinceIndex = index
        } else {
            sinceIndex = untilIndex - (defaultDays - 1)
            guard let text = civilDate(day: sinceIndex) else { return .invalidDate }
            sinceText = text
        }
        guard sinceIndex <= untilIndex else { return .invalidRange }
        let days = untilIndex - sinceIndex + 1
        guard days <= maxDays else { return .rangeTooLarge }
        return .window(Window(since: sinceText, until: untilText, timeZone: validTimeZone, days: days))
    }

    /// `today` in the person's own calendar for the given IANA zone.
    public static func today(_ now: Date = Date(), timeZone: String = defaultTimeZone) -> String? {
        guard let zone = TimeZone(identifier: timeZone) else { return nil }
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = zone
        let parts = calendar.dateComponents([.year, .month, .day], from: now)
        guard let year = parts.year, let month = parts.month, let day = parts.day else { return nil }
        return String(format: "%04d-%02d-%02d", year, month, day)
    }

    /// §13.8: the `since` date for a window of `lastDays` days that ends on
    /// `until`, or `nil` when either the span or `until` is invalid. The usage
    /// page's 30/92-day picker needs it; `window(...)` clamps what comes back.
    public static func sinceDate(lastDays: Int, until: String) -> String? {
        guard lastDays >= 1, let index = dayIndex(until) else { return nil }
        return civilDate(day: index - (lastDays - 1))
    }

    public static func classify(_ outcome: TonoCloudOutcome) -> Outcome {
        switch outcome {
        case .signedOut: return .signedOut
        case .transportFailure: return .transient
        case .answer(let answer):
            switch answer.status {
            case 200:
                guard let object = answer.object(), let summary = summary(object) else { return .protocolError }
                return .summary(summary)
            case 400:
                let code = TonoCloudErrorBody.parse(answer)?.code
                return code == TonoCloudClientErrorCode.rangeTooLarge ? .rangeTooLarge : .invalidRequest
            case 401: return .unauthorized
            case 403: return .rejected
            default: return .transient
            }
        }
    }

    static func summary(_ object: [String: Any]) -> TonoUsageSummary? {
        guard let since = object["since"] as? String, dayIndex(since) != nil,
              let until = object["until"] as? String, dayIndex(until) != nil,
              let tz = object["tz"] as? String, isValidTimeZone(tz) != nil,
              let versions = object["price_versions"] as? [Any],
              let rawDays = object["days"] as? [Any] else { return nil }
        var priceVersions: [String] = []
        for version in versions {
            guard let text = version as? String else { return nil }
            priceVersions.append(text)
        }
        var days: [TonoUsageDay] = []
        for raw in rawDays {
            guard let day = usageDay(raw) else { return nil }
            days.append(day)
        }
        return TonoUsageSummary(since: since, until: until, timeZone: tz,
                                priceVersions: priceVersions, days: days)
    }

    static func usageDay(_ raw: Any) -> TonoUsageDay? {
        guard let object = raw as? [String: Any],
              let date = object["date"] as? String, dayIndex(date) != nil,
              let charged = object["charged_micro_credits"] as? String,
              TonoCloudWalletProtocol.isMicroCredits(charged),
              let rawRoutes = object["routes"] as? [Any] else { return nil }
        var routes: [TonoUsageRoute] = []
        for item in rawRoutes {
            guard let object = item as? [String: Any],
                  let route = object["route"] as? String, !route.isEmpty,
                  let count = integer(object["count"]), count >= 0,
                  let charged = object["charged_micro_credits"] as? String,
                  TonoCloudWalletProtocol.isMicroCredits(charged),
                  let rawQuantity = object["quantity"] as? [String: Any] else { return nil }
            var quantity: [String: Int] = [:]
            for (key, value) in rawQuantity {
                guard let number = integer(value), number >= 0 else { return nil }
                quantity[key] = number
            }
            routes.append(TonoUsageRoute(route: route, count: count,
                                         chargedMicroCredits: charged, quantity: quantity))
        }
        return TonoUsageDay(date: date, chargedMicroCredits: charged, routes: routes)
    }

    /// A JSON integer (a `Bool` and a fraction are not one).
    static func integer(_ raw: Any?) -> Int? {
        guard let number = raw as? NSNumber, CFGetTypeID(number) != CFBooleanGetTypeID() else { return nil }
        let value = number.doubleValue
        guard value == value.rounded(), value >= 0, value <= Double(Int32.max) else { return nil }
        return Int(value)
    }

    public static func isValidTimeZone(_ name: String) -> String? {
        guard !name.isEmpty, name.utf8.count <= 64, TimeZone(identifier: name) != nil else { return nil }
        return name
    }

    // MARK: - Civil dates

    /// `YYYY-MM-DD` → days since 1970-01-01, or `nil` when the text is not a real
    /// date in that form (`2026-02-30` is refused, not clamped).
    static func dayIndex(_ text: String) -> Int? {
        let parts = text.split(separator: "-", omittingEmptySubsequences: false)
        guard parts.count == 3, parts[0].count == 4, parts[1].count == 2, parts[2].count == 2,
              let year = Int(parts[0]), let month = Int(parts[1]), let day = Int(parts[2]),
              month >= 1, month <= 12, day >= 1 else { return nil }
        let index = Self.dayIndex(year: year, month: month, day: day)
        guard let roundTrip = civilDate(day: index), roundTrip == text else { return nil }
        return index
    }

    static func dayIndex(year: Int, month: Int, day: Int) -> Int {
        var year = year
        if month <= 2 { year -= 1 }
        let era = (year >= 0 ? year : year - 399) / 400
        let yearOfEra = year - era * 400
        let monthPrime = (month + 9) % 12
        let dayOfYear = (153 * monthPrime + 2) / 5 + day - 1
        let dayOfEra = yearOfEra * 365 + yearOfEra / 4 - yearOfEra / 100 + dayOfYear
        return era * 146_097 + dayOfEra - 719_468
    }

    /// The inverse of `dayIndex(year:month:day:)`.
    static func civilDate(day: Int) -> String? {
        guard day > -1_000_000, day < 4_000_000 else { return nil }
        let shifted = day + 719_468
        let era = (shifted >= 0 ? shifted : shifted - 146_096) / 146_097
        let dayOfEra = shifted - era * 146_097
        let yearOfEra = (dayOfEra - dayOfEra / 1_460 + dayOfEra / 36_524 - dayOfEra / 146_096) / 365
        var year = yearOfEra + era * 400
        let dayOfYear = dayOfEra - (365 * yearOfEra + yearOfEra / 4 - yearOfEra / 100)
        let monthPrime = (5 * dayOfYear + 2) / 153
        let dayOfMonth = dayOfYear - (153 * monthPrime + 2) / 5 + 1
        let month = monthPrime < 10 ? monthPrime + 3 : monthPrime - 9
        if month <= 2 { year += 1 }
        return String(format: "%04d-%02d-%02d", year, month, dayOfMonth)
    }
}
