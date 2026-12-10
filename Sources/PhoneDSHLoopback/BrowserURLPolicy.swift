// SPDX-License-Identifier: MIT
import Foundation
#if canImport(Darwin)
import Darwin
#elseif canImport(Glibc)
import Glibc
#endif

// MARK: - URL Security Policy & Configurable Search Engine

public enum BrowserURLValidationError: Error, LocalizedError, Equatable, Sendable {
    case empty
    case invalidURL
    case disallowedScheme(String)
    case blockedHost(String)

    public var errorDescription: String? {
        switch self {
        case .empty:
            return "URL 不能为空。"
        case .invalidURL:
            return "无效的 URL 格式。"
        case .disallowedScheme(let scheme):
            return "内置浏览器不支持该协议：\(scheme)（仅允许 http / https）。"
        case .blockedHost(let host):
            return "安全限制：内置浏览器禁止访问本机或回环地址（\(host)）。"
        }
    }
}

/// Configurable search engine used by the built-in browser omnibar when the user
/// enters a search query instead of a URL. Both iOS and Android share the same
/// locale-aware default and validate every constructed search URL through
/// `BrowserURLPolicy.validate`.
public enum BrowserSearchEngine: Equatable, Sendable {
    case duckDuckGo
    case wikipedia
    case custom(template: String)

    public static let storageKey = "pdsh.browser.searchEngine"

    public static func defaultForLocale(_ localeIdentifier: String? = Locale.current.identifier) -> BrowserSearchEngine {
        _ = localeIdentifier
        return .duckDuckGo
    }

    public static func fromStoredID(_ raw: String?) -> BrowserSearchEngine {
        let trimmed = (raw ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        switch trimmed {
        case "", "duckduckgo":
            return .duckDuckGo
        case "wikipedia":
            return .wikipedia
        default:
            if trimmed.hasPrefix("custom:") {
                let template = String(trimmed.dropFirst("custom:".count)).trimmingCharacters(in: .whitespacesAndNewlines)
                if !template.isEmpty {
                    return .custom(template: template)
                }
            }
            return .duckDuckGo
        }
    }

    public var storedID: String {
        switch self {
        case .duckDuckGo:
            return "duckduckgo"
        case .wikipedia:
            return "wikipedia"
        case .custom(let template):
            return "custom:\(template)"
        }
    }

    public var homeURLString: String {
        switch self {
        case .duckDuckGo:
            return "https://html.duckduckgo.com/html/"
        case .wikipedia:
            return "https://en.wikipedia.org"
        case .custom(let template):
            let sample = template.replacingOccurrences(of: "{query}", with: "")
            if let parsed = URL(string: sample), let scheme = parsed.scheme, let host = parsed.host {
                return "\(scheme)://\(host)"
            }
            return "https://html.duckduckgo.com/html/"
        }
    }

    public func searchURL(for query: String) throws -> URL {
        let encoded = Self.encodeQueryComponent(query)
        let raw: String
        switch self {
        case .duckDuckGo:
            raw = "https://html.duckduckgo.com/html/?q=\(encoded)"
        case .wikipedia:
            raw = "https://en.wikipedia.org/w/index.php?search=\(encoded)"
        case .custom(let template):
            let trimmed = template.trimmingCharacters(in: .whitespacesAndNewlines)
            if trimmed.contains("{query}") {
                raw = trimmed.replacingOccurrences(of: "{query}", with: encoded)
            } else {
                raw = trimmed + encoded
            }
        }
        return try BrowserURLPolicy.validate(raw, allowAboutBlank: false)
    }

    private static func encodeQueryComponent(_ value: String) -> String {
        var allowed = CharacterSet.urlQueryAllowed
        allowed.remove(charactersIn: "&=?+#")
        return value.addingPercentEncoding(withAllowedCharacters: allowed) ?? value
    }
}

/// Validates every URL entering the built-in browser (both MCP tool arguments and
/// WebView navigation delegates). Blocks non-HTTP(S) schemes and loopback/unspecified
/// addresses (including all IPv6 and IPv4-mapped/compatible spellings) so untrusted
/// web pages can never reach phoneDSH's loopback server.
public enum BrowserURLPolicy {
    public static func validate(_ raw: String, allowAboutBlank: Bool = false) throws -> URL {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { throw BrowserURLValidationError.empty }
        if allowAboutBlank && trimmed.lowercased() == "about:blank" {
            return URL(string: "about:blank")!
        }
        guard let url = URL(string: trimmed), let scheme = url.scheme?.lowercased() else {
            throw BrowserURLValidationError.invalidURL
        }
        guard scheme == "http" || scheme == "https" else {
            throw BrowserURLValidationError.disallowedScheme(scheme)
        }
        guard let host = url.host?.trimmingCharacters(in: .whitespacesAndNewlines), !host.isEmpty else {
            throw BrowserURLValidationError.invalidURL
        }
        if isBlockedHost(host) {
            throw BrowserURLValidationError.blockedHost(host)
        }
        return url
    }

    /// Validates a `browser_fetch` URL: allows relative paths (`/api/items`, `items`) against
    /// the current page origin, or an explicit validated `http(s)` URL (still blocking loopback).
    public static func validateFetchURL(_ raw: String) throws -> String {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { throw BrowserURLValidationError.empty }
        if trimmed.hasPrefix("//") {
            let url = try validate("https:\(trimmed)", allowAboutBlank: false)
            return url.absoluteString
        }
        if trimmed.contains("://") || trimmed.contains(":") {
            let lower = trimmed.lowercased()
            if lower.hasPrefix("http://") || lower.hasPrefix("https://") {
                return try validate(trimmed, allowAboutBlank: false).absoluteString
            }
            if let colon = lower.firstIndex(of: ":"), !lower[..<colon].contains("/") {
                throw BrowserURLValidationError.disallowedScheme(String(lower[..<colon]))
            }
        }
        return trimmed
    }

    /// Normalizes interactive user input from the browser omnibar: accepts full URLs,
    /// bare domains (`github.com`), or turns search queries into a search URL using
    /// the configured `BrowserSearchEngine`.
    public static func normalizeUserInput(
        _ raw: String,
        searchEngine: BrowserSearchEngine = BrowserSearchEngine.defaultForLocale()
    ) throws -> URL {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { throw BrowserURLValidationError.empty }
        if trimmed.lowercased() == "about:blank" {
            return URL(string: "about:blank")!
        }
        if trimmed.contains("://") {
            return try validate(trimmed, allowAboutBlank: false)
        }
        let lower = trimmed.lowercased()
        if lower.hasPrefix("javascript:") || lower.hasPrefix("file:") || lower.hasPrefix("data:") || lower.hasPrefix("content:") {
            let scheme = String(lower.prefix { $0 != ":" })
            throw BrowserURLValidationError.disallowedScheme(scheme)
        }
        let hasWhitespace = trimmed.rangeOfCharacter(from: .whitespacesAndNewlines) != nil
        if !hasWhitespace && trimmed.contains(".") {
            return try validate("https://" + trimmed, allowAboutBlank: false)
        }
        return try searchEngine.searchURL(for: trimmed)
    }

    /// Returns true if `target` explicitly selects an `input[type=password]` field.
    /// Used as an immediate server-side guard complementing the in-page DOM check.
    public static func isPasswordTargetSelector(_ target: String?) -> Bool {
        guard let target else { return false }
        let normalized = target.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard !normalized.isEmpty else { return false }
        return normalized.range(
            of: #"\[[^\]]*\btype\s*=\s*['"]?password['"]?[^\]]*\]"#,
            options: .regularExpression
        ) != nil
    }

    public static func isBlockedHost(_ rawHost: String) -> Bool {
        var host = rawHost.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let startsBracket = host.hasPrefix("[")
        let endsBracket = host.hasSuffix("]")
        if startsBracket || endsBracket {
            guard startsBracket && endsBracket && host.count >= 2 else { return true }
            host = String(host.dropFirst().dropLast())
        }
        if let pct = host.firstIndex(of: "%") {
            host = String(host[..<pct])
        }
        while host.hasSuffix(".") {
            host.removeLast()
        }
        if host.isEmpty { return true }
        if host == "localhost" || host.hasSuffix(".localhost") || host == "localhost.localdomain" {
            return true
        }
        if host.contains(":") {
            return isBlockedIPv6Literal(host)
        }
        return isBlockedIPv4Literal(host)
    }

    /// Parses any host containing `:` strictly as an IPv6 literal via `inet_pton(AF_INET6, ...)`.
    /// Blocks unspecified (`::`), loopback (`::1`), IPv4-mapped/compatible loopback and unspecified
    /// addresses, and fails closed on ANY unparsable literal.
    private static func isBlockedIPv6Literal(_ host: String) -> Bool {
        var addr = in6_addr()
        let rc = host.withCString { cstr in
            inet_pton(AF_INET6, cstr, &addr)
        }
        guard rc == 1 else {
            return true
        }
        let bytes: [UInt8] = withUnsafeBytes(of: &addr) { Array($0) }
        guard bytes.count == 16 else { return true }

        // Unspecified `::` (all 16 bytes zero)
        if bytes.allSatisfy({ $0 == 0 }) { return true }
        // Loopback `::1` (first 15 bytes zero, last byte 1)
        if bytes[0..<15].allSatisfy({ $0 == 0 }) && bytes[15] == 1 { return true }

        // IPv4-mapped `::ffff:a.b.c.d`
        let isIPv4Mapped = bytes[0..<10].allSatisfy({ $0 == 0 }) && bytes[10] == 0xFF && bytes[11] == 0xFF
        // IPv4-compatible `::a.b.c.d`
        let isIPv4Compatible = bytes[0..<12].allSatisfy({ $0 == 0 })
        if isIPv4Mapped || isIPv4Compatible {
            let b0 = bytes[12]
            let allZeroV4 = bytes[12] == 0 && bytes[13] == 0 && bytes[14] == 0 && bytes[15] == 0
            if b0 == 127 || allZeroV4 {
                return true
            }
        }
        return false
    }

    private static func isBlockedIPv4Literal(_ host: String) -> Bool {
        let parts = host.split(separator: ".", omittingEmptySubsequences: false)
        guard (1...4).contains(parts.count) else { return false }
        var nums: [UInt64] = []
        for part in parts {
            guard !part.isEmpty else { return false }
            let s = String(part)
            let parsed: UInt64?
            if s.hasPrefix("0x") {
                parsed = UInt64(s.dropFirst(2), radix: 16)
            } else if s.hasPrefix("0") && s.count > 1 {
                parsed = UInt64(s.dropFirst(1), radix: 8)
            } else {
                parsed = UInt64(s, radix: 10)
            }
            guard let v = parsed else { return false }
            nums.append(v)
        }
        let ipv4: UInt32
        switch nums.count {
        case 1:
            guard nums[0] <= UInt64(UInt32.max) else { return false }
            ipv4 = UInt32(nums[0])
        case 2:
            guard nums[0] <= 0xFF, nums[1] <= 0xFFFFFF else { return false }
            ipv4 = UInt32((nums[0] << 24) | nums[1])
        case 3:
            guard nums[0] <= 0xFF, nums[1] <= 0xFF, nums[2] <= 0xFFFF else { return false }
            ipv4 = UInt32((nums[0] << 24) | (nums[1] << 16) | nums[2])
        case 4:
            guard nums.allSatisfy({ $0 <= 0xFF }) else { return false }
            ipv4 = UInt32((nums[0] << 24) | (nums[1] << 16) | (nums[2] << 8) | nums[3])
        default:
            return false
        }
        let firstOctet = (ipv4 >> 24) & 0xFF
        return firstOctet == 127 || ipv4 == 0
    }
}
