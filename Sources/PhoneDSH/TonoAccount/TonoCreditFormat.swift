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
