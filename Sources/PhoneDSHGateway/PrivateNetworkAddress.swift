// SPDX-License-Identifier: MIT
// spec/v1/gateway-security.md §5 "Classes" (PC-20261216-private-lan-egress):
// the one IP-literal class the egress allow-list admits without an entry.
// Mirrors Kotlin `PrivateNetworkAddress` byte for byte; the shared judge is
// spec/v1/golden/gateway/egress-008…013.json.

import Foundation

public enum PrivateNetworkAddress {
    /// True when `host` is a strict private-LAN IP literal: IPv4 10/8,
    /// 172.16/12, 192.168/16, 169.254/16, 100.64/10; IPv6 fc00::/7, fe80::/10;
    /// or IPv4-mapped IPv6 whose IPv4 part is one of those. Loopback,
    /// unspecified, multicast, public literals and every DNS name are false.
    public static func isPrivateLANLiteral(_ host: String) -> Bool {
        var text = host
        if text.hasPrefix("["), text.hasSuffix("]") { text = String(text.dropFirst().dropLast()) }
        if let v4 = parseIPv4(text) { return isPrivateIPv4(v4) }
        guard let v6 = parseIPv6(text) else { return false }
        if v6[0..<5].allSatisfy({ $0 == 0 }), v6[5] == 0xFFFF {
            let a = UInt8(v6[6] >> 8), b = UInt8(v6[6] & 0xFF), c = UInt8(v6[7] >> 8), d = UInt8(v6[7] & 0xFF)
            return isPrivateIPv4([a, b, c, d])
        }
        return (v6[0] & 0xFE00) == 0xFC00 || (v6[0] & 0xFFC0) == 0xFE80
    }

    static func isPrivateIPv4(_ o: [UInt8]) -> Bool {
        switch (o[0], o[1]) {
        case (10, _): return true
        case (172, 16...31): return true
        case (192, 168): return true
        case (169, 254): return true
        case (100, 64...127): return true
        default: return false
        }
    }

    /// Strict dotted quad: four parts, each `0` or `[1-9][0-9]{0,2}` ≤ 255.
    static func parseIPv4(_ text: String) -> [UInt8]? {
        let parts = text.split(separator: ".", omittingEmptySubsequences: false)
        guard parts.count == 4 else { return nil }
        var out: [UInt8] = []
        for part in parts {
            let scalars = Array(part.unicodeScalars)
            guard (1...3).contains(scalars.count),
                  scalars.allSatisfy({ ("0"..."9").contains($0) }),
                  scalars.count == 1 || scalars[0] != "0",
                  let value = Int(part), value <= 255 else { return nil }
            out.append(UInt8(value))
        }
        return out
    }

    /// RFC 4291 text form (one `::` at most, 1–4 hex digits per group, an
    /// optional trailing strict dotted quad). No zone id. Returns 8 groups.
    static func parseIPv6(_ text: String) -> [UInt16]? {
        guard text.contains(":"), !text.contains("%"), text.unicodeScalars.count <= 45 else { return nil }
        var tail: [UInt16] = []
        var body = text
        if let lastColon = text.lastIndex(of: ":"), text[text.index(after: lastColon)...].contains(".") {
            guard let v4 = parseIPv4(String(text[text.index(after: lastColon)...])) else { return nil }
            tail = [UInt16(v4[0]) << 8 | UInt16(v4[1]), UInt16(v4[2]) << 8 | UInt16(v4[3])]
            body = String(text[...lastColon])
            if body.hasSuffix(":") && !body.hasSuffix("::") { body.removeLast() }
        }
        func groups(_ s: Substring) -> [UInt16]? {
            if s.isEmpty { return [] }
            var out: [UInt16] = []
            for g in s.split(separator: ":", omittingEmptySubsequences: false) {
                guard (1...4).contains(g.count), g.unicodeScalars.allSatisfy({ $0.properties.isASCIIHexDigit }),
                      let v = UInt16(g, radix: 16) else { return nil }
                out.append(v)
            }
            return out
        }
        let halves = body.components(separatedBy: "::")
        let need = 8 - tail.count
        if halves.count == 1 {
            guard let all = groups(Substring(body)), all.count == need else { return nil }
            return all + tail
        }
        guard halves.count == 2,
              let head = groups(Substring(halves[0])), let rest = groups(Substring(halves[1])),
              head.count + rest.count < need else { return nil }
        return head + Array(repeating: 0, count: need - head.count - rest.count) + rest + tail
    }
}
