// SPDX-License-Identifier: MIT
// phone-dsh SDK — PhoneDSH: credit display in integer micro-credits.
//
// spec/v1/tono-account.md §13.2. Money is never a floating point number here:
// every value is an integer decimal string divided by 1 000 000 by string
// arithmetic, so 3999876543 prints 3999.87 on every platform. A debt is rounded
// **up**, because "已欠费 0 积分" beside a 402 is worse than a rounding-up
// decimal: 1 … 9 999 micro-credits show 0.01.

import Foundation

public enum TonoCreditFormat {
    public static let microCreditsPerCredit = 1_000_000

    /// A non-negative amount, truncated toward zero to two decimals. A negative
    /// input is not an amount (§10 keeps `available_micro_credits` unsigned).
    public static func amount(_ micro: String) -> String? {
        guard let value = split(micro), !value.negative else { return nil }
        return render(value, roundingUp: false, explicitSign: false)
    }

    /// A debt: `0` stays `0`, anything non-zero rounds up to 0.01.
    public static func debt(_ micro: String) -> String? {
        guard let value = split(micro), !value.negative else { return nil }
        return render(value, roundingUp: true, explicitSign: false)
    }

    /// A signed ledger delta: `+6`, `-0.01`, `-1.23`. A non-zero delta never
    /// shows `0`, so a change smaller than one hundredth shows as 0.01.
    public static func delta(_ micro: String) -> String? {
        guard let value = split(micro) else { return nil }
        guard value.digits.contains(where: { $0 != "0" }) else { return "0" }
        let text = render(value, roundingUp: false, explicitSign: true)
        if text == "0" || text == "-0" { return value.negative ? "-0.01" : "+0.01" }
        return text
    }

    /// `nil` for anything that is not `-?[0-9]{1,30}`.
    static func split(_ micro: String) -> (negative: Bool, digits: String)? {        var digits = Substring(micro)
        var negative = false
        if digits.first == "-" {
            negative = true
            digits = digits.dropFirst()
        }
        guard !digits.isEmpty, digits.count <= 30, digits.allSatisfy({ $0 >= "0" && $0 <= "9" }) else {
            return nil
        }
        return (negative && digits.contains(where: { $0 != "0" }), String(digits))
    }

    /// The sum of non-negative micro-credit strings, still exact: `nil` when any
    /// member is not one.
    public static func sum(_ values: [String]) -> String? {
        var total = "0"
        for value in values {
            guard let part = split(value), !part.negative else { return nil }
            total = addDecimal(total, part.digits)
        }
        return total
    }

    /// The largest non-negative value, by digit length then lexicographic order —
    /// exact for any length, unlike a `Double` comparison.
    public static func maximum(_ values: [String]) -> String? {
        var best: String?
        for value in values {
            guard let part = split(value), !part.negative else { continue }
            let digits = trimmed(part.digits)
            if let current = best {
                if compare(digits, trimmed(current)) > 0 { best = digits }
            } else {
                best = digits
            }
        }
        return best
    }

    /// A presentation-only ratio (0…1) for a bar height; never used for an amount.
    public static func barFraction(_ micro: String, of maximum: String) -> Double? {
        guard let value = Double(split(micro)?.digits ?? ""), let top = Double(split(maximum)?.digits ?? ""),
              top > 0 else { return nil }
        return min(max(value / top, 0), 1)
    }

    private static func trimmed(_ digits: String) -> String {
        var text = digits
        while text.count > 1 && text.hasPrefix("0") { text.removeFirst() }
        return text
    }

    private static func compare(_ left: String, _ right: String) -> Int {
        if left.count != right.count { return left.count < right.count ? -1 : 1 }
        if left == right { return 0 }
        return left < right ? -1 : 1
    }

    private static func addDecimal(_ left: String, _ right: String) -> String {
        let lhs = Array(left.reversed()), rhs = Array(right.reversed())
        var out = ""
        var carry = 0
        for index in 0..<max(lhs.count, rhs.count) {
            let a = index < lhs.count ? Int(String(lhs[index]))! : 0
            let b = index < rhs.count ? Int(String(rhs[index]))! : 0
            let sum = a + b + carry
            out = String(sum % 10) + out
            carry = sum / 10
        }
        if carry > 0 { out = String(carry) + out }
        return out
    }

    private static func render(_ value: (negative: Bool, digits: String),
                               roundingUp: Bool, explicitSign: Bool) -> String {
        var digits = value.digits
        if roundingUp { digits = add(9_999, to: digits) }
        if digits.count < 7 { digits = String(repeating: "0", count: 7 - digits.count) + digits }
        var integer = String(digits.dropLast(6))
        while integer.count > 1 && integer.hasPrefix("0") { integer.removeFirst() }
        var fraction = String(digits.suffix(6).prefix(2))
        while fraction.hasSuffix("0") { fraction.removeLast() }
        let magnitude = fraction.isEmpty ? integer : "\(integer).\(fraction)"
        guard value.negative else { return explicitSign && magnitude != "0" ? "+" + magnitude : magnitude }
        return "-" + magnitude
    }

    /// `digits + addend` on the decimal string: rounds a 6-decimal value up to the
    /// next hundredth without ever building a binary integer.
    private static func add(_ addend: Int, to digits: String) -> String {
        var value = Array(digits)
        var carry = addend
        var index = value.count - 1
        while carry > 0 && index >= 0 {
            let sum = Int(String(value[index]))! + carry
            value[index] = Character(String(sum % 10))
            carry = sum / 10
            index -= 1
        }
        var text = String(value)
        if carry > 0 { text = String(carry) + text }
        while text.count > 1 && text.hasPrefix("0") { text.removeFirst() }
        return text
    }
}

/// Presentation-only rendering of the canonical strings above.
///
/// §13.2 owns the *value*: `TonoCreditFormat.amount`, `.debt` and `.delta` round
/// once and are what the shared golden vectors compare. This namespace only
/// inserts thousands separators into the integer part of those strings and turns
/// the cloud's ISO timestamps into Chinese dates. It never re-rounds, never
/// re-sums and never becomes a second authority for an amount: every function
/// here starts from the canonical string.
public enum TonoCreditPresentation {
    public static let zhLocale = Locale(identifier: "zh_CN")

    // MARK: - Amounts

    /// `3069.37` → `3,069.37`; `4000` → `4,000`; `-1.23` → `-1.23`.
    /// Digits, the sign and the decimals are those of the input string.
    public static func grouped(_ canonical: String) -> String {
        var sign = ""
        var body = Substring(canonical)
        if body.first == "-" || body.first == "+" {
            sign = String(body.first!)
            body = body.dropFirst()
        }
        let parts = body.split(separator: ".", maxSplits: 1, omittingEmptySubsequences: false)
        let integer = String(parts.first ?? "")
        guard !integer.isEmpty, integer.allSatisfy({ $0 >= "0" && $0 <= "9" }) else { return canonical }
        var grouped = ""
        for (offset, character) in integer.reversed().enumerated() {
            if offset > 0 && offset % 3 == 0 { grouped.append(",") }
            grouped.append(character)
        }
        let fraction = parts.count > 1 ? "." + String(parts[1]) : ""
        return sign + String(grouped.reversed()) + fraction
    }

    /// Whole credits when there is no fractional part (`4,000`), otherwise the
    /// canonical two-decimal value (`3,069.37`).
    public static func credits(_ micro: String) -> String {
        guard let value = TonoCreditFormat.amount(micro) else { return "—" }
        return grouped(value)
    }

    /// The §13.2 debt rule, grouped: a non-zero debt never shows `0`.
    public static func debt(_ micro: String) -> String {
        guard let value = TonoCreditFormat.debt(micro) else { return "—" }
        return grouped(value)
    }

    /// A signed ledger delta, grouped: `+6,000`, `-1.23`, `+0.01`.
    public static func delta(_ micro: String) -> String {
        guard let value = TonoCreditFormat.delta(micro) else { return micro }
        return grouped(value)
    }

    /// A product's server-side credits: whole numbers dominate here, so `4,000 积分`.
    public static func productCredits(_ micro: String) -> String { credits(micro) }

    // MARK: - Dates

    /// `2027-05-22` or an ISO-8601 timestamp → `2027年5月22日`.
    public static func day(_ iso: String, timeZone: TimeZone? = nil) -> String {
        guard let date = date(from: iso) else { return iso }
        return formatter("yyyy年M月d日", timeZone: timeZone).string(from: date)
    }

    /// A ledger or order timestamp → `5月22日 10:11` in the phone's own zone.
    public static func dayTime(_ iso: String, timeZone: TimeZone? = nil) -> String {
        guard let date = date(from: iso) else { return iso }
        return formatter("M月d日 HH:mm", timeZone: timeZone).string(from: date)
    }

    /// The same compact form for a value that is already a `Date`.
    public static func dayTime(_ date: Date, timeZone: TimeZone? = nil) -> String {
        formatter("M月d日 HH:mm", timeZone: timeZone).string(from: date)
    }

    /// `2027年5月22日` for a `Date`.
    public static func day(_ date: Date, timeZone: TimeZone? = nil) -> String {
        formatter("yyyy年M月d日", timeZone: timeZone).string(from: date)
    }

    /// A usage bucket's `YYYY-MM-DD`, formatted without a time zone shift: the
    /// bucket already is the person's local day.
    public static func usageDay(_ text: String) -> String {
        let parts = text.split(separator: "-", omittingEmptySubsequences: false)
        guard parts.count == 3, let month = Int(parts[1]), let day = Int(parts[2]) else {
            return day(text)
        }
        return "\(parts[0])年\(month)月\(day)日"
    }

    // MARK: - Parsing

    static func date(from iso: String) -> Date? {
        if let date = fractionalFormatter.date(from: iso) { return date }
        if let date = plainFormatter.date(from: iso) { return date }
        // A plain `YYYY-MM-DD` is a calendar day, not an instant: read it in the
        // person's zone so it does not move to the previous day.
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = .current
        let parts = iso.split(separator: "-", omittingEmptySubsequences: false)
        guard parts.count == 3, parts[0].count == 4,
              let year = Int(parts[0]), let month = Int(parts[1]), let day = Int(parts[2]),
              let date = calendar.date(from: DateComponents(year: year, month: month, day: day))
        else { return nil }
        return date
    }

    private static let fractionalFormatter: ISO8601DateFormatter = {
        let formatter = ISO8601DateFormatter()
        formatter.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        return formatter
    }()

    private static let plainFormatter: ISO8601DateFormatter = {
        let formatter = ISO8601DateFormatter()
        formatter.formatOptions = [.withInternetDateTime]
        return formatter
    }()

    private static func formatter(_ pattern: String, timeZone: TimeZone?) -> DateFormatter {
        let formatter = DateFormatter()
        formatter.locale = zhLocale
        formatter.calendar = Calendar(identifier: .gregorian)
        formatter.timeZone = timeZone ?? .current
        formatter.dateFormat = pattern
        return formatter
    }
}
