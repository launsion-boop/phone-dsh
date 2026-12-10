// SPDX-License-Identifier: MIT
import Foundation

/// Non-secret validation errors for `pdsh-enroll-v1` enrollment bundles
/// (`spec/device/v1/open-device.md` §2.3, `spec/device/v1/metalio-elf-app.md` §3.2).
/// Never embeds raw input or Bearer token bytes.
public enum OpenDeviceEnrollmentError: Error, Equatable, LocalizedError, Sendable {
    case payloadTooLarge
    case invalidJSON
    case invalidSchema
    case invalidURL
    case invalidPins
    case invalidToken

    public var errorDescription: String? {
        switch self {
        case .payloadTooLarge:
            return "Enrollment bundle exceeds 512 UTF-8 bytes"
        case .invalidJSON:
            return "Enrollment bundle is not valid UTF-8 JSON"
        case .invalidSchema:
            return "Enrollment bundle must be a closed pdsh-enroll-v1 JSON object (v=1, url, pins, token)"
        case .invalidURL:
            return "Enrollment bundle URL must be a canonical HTTPS /mcp endpoint (port 443 omitted)"
        case .invalidPins:
            return "Enrollment bundle must carry 1 or 2 distinct RFC 7469 sha256/ SPKI pins"
        case .invalidToken:
            return "Enrollment bundle token must be 32 to 128 printable ASCII bytes without whitespace"
        }
    }
}

/// Validated `pdsh-enroll-v1` enrollment bundle (`spec/device/v1/open-device.md` §2.3).
/// `description` and `debugDescription` always redact `token`.
public struct OpenDeviceEnrollmentBundle: Sendable, Equatable, CustomStringConvertible, CustomDebugStringConvertible {
    public static let supportedVersion = 1
    public static let maxJsonBytes = 512
    public static let minTokenBytes = 32
    public static let maxTokenBytes = 128
    public static let maxPins = LANCertificatePinStore.maxPinsPerEndpoint

    public let version: Int
    public let url: String
    public let endpoint: LANEndpoint
    public let pins: [LANCertificatePin]
    public let token: String

    public var host: String { endpoint.host }
    public var port: Int { endpoint.port }
    public var pinStrings: [String] { pins.map(\.value) }

    /// Canonical `https://{host}[:port]` origin (port 443 omitted).
    public var baseOrigin: String {
        let schemePrefix = "https://"
        return port == 443 ? "\(schemePrefix)\(host)" : "\(schemePrefix)\(host):\(port)"
    }

    public var mcpURL: URL? { URL(string: url) }

    public var description: String {
        "OpenDeviceEnrollmentBundle(v:\(version), url:\(url), pins:\(pins.count), token:<redacted>)"
    }

    public var debugDescription: String { description }

    /// Creates a validated enrollment bundle from already-extracted components.
    public init(url: String, pinStrings: [String], token: String) throws {
        guard let endpoint = Self.canonicalEndpoint(forURL: url) else {
            throw OpenDeviceEnrollmentError.invalidURL
        }
        guard (1...Self.maxPins).contains(pinStrings.count) else {
            throw OpenDeviceEnrollmentError.invalidPins
        }
        var parsedPins: [LANCertificatePin] = []
        parsedPins.reserveCapacity(pinStrings.count)
        for rawPin in pinStrings {
            guard let pin = LANCertificatePin(rawPin) else {
                throw OpenDeviceEnrollmentError.invalidPins
            }
            parsedPins.append(pin)
        }
        guard Set(parsedPins).count == parsedPins.count else {
            throw OpenDeviceEnrollmentError.invalidPins
        }
        guard Self.isValidToken(token) else {
            throw OpenDeviceEnrollmentError.invalidToken
        }
        self.version = Self.supportedVersion
        self.url = url
        self.endpoint = endpoint
        self.pins = parsedPins
        self.token = token
    }

    /// Strict parser for `pdsh-enroll-v1` compact UTF-8 JSON enrollment bundles.
    ///
    /// This is the single enrollment authority: `MetalioAppBinding` no longer carries a second
    /// parser. Duplicate member names at any depth are rejected, `v` must be the integer 1,
    /// the object is closed to exactly `v`/`url`/`pins`/`token`, and the URL/pins/token rules
    /// are the ones enforced by `init`.
    public static func parse(_ raw: String) throws -> OpenDeviceEnrollmentBundle {
        guard raw.utf8.count <= maxJsonBytes else {
            throw OpenDeviceEnrollmentError.payloadTooLarge
        }
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { throw OpenDeviceEnrollmentError.invalidJSON }

        let value: StrictJSONValue
        do {
            value = try StrictJSON.parse(trimmed)
        } catch StrictJSONError.duplicateMember {
            throw OpenDeviceEnrollmentError.invalidSchema
        } catch {
            throw OpenDeviceEnrollmentError.invalidJSON
        }

        guard case .object(let members) = value,
              Set(members.keys) == ["v", "url", "pins", "token"],
              case .integer(let version)? = members["v"], version == supportedVersion,
              case .string(let url)? = members["url"],
              case .array(let pinValues)? = members["pins"],
              case .string(let token)? = members["token"] else {
            throw OpenDeviceEnrollmentError.invalidSchema
        }
        var pins: [String] = []
        pins.reserveCapacity(pinValues.count)
        for item in pinValues {
            guard case .string(let pin) = item else {
                throw OpenDeviceEnrollmentError.invalidSchema
            }
            pins.append(pin)
        }
        return try OpenDeviceEnrollmentBundle(url: url, pinStrings: pins, token: token)
    }

    public static func parseOrNil(_ raw: String) -> OpenDeviceEnrollmentBundle? {
        try? parse(raw)
    }

    /// Validates a `pdsh-enroll-v1` Bearer token: 32–128 printable ASCII bytes (`0x21..0x7E`, no whitespace).
    public static func isValidToken(_ value: String) -> Bool {
        let bytes = Array(value.utf8)
        guard (minTokenBytes...maxTokenBytes).contains(bytes.count) else { return false }
        return bytes.allSatisfy { $0 >= 0x21 && $0 <= 0x7E }
    }

    /// Parses and strictly validates a canonical `https://{host}[:port]/mcp` endpoint URL:
    /// - `https://` scheme only, printable ASCII only (no whitespace/controls)
    /// - `H == LANDeviceCandidate.hostname(H)` (`lan-names-v2`: lowercase LDH, no root dot, no `xn--`, no IP literal)
    /// - Exact path `/mcp`, no userinfo, query, or fragment
    /// - Port `443` MUST be omitted; any explicit port is `1...65535` with no leading zeros
    public static func canonicalEndpoint(forURL url: String) -> LANEndpoint? {
        let prefix = "https://"
        guard url.hasPrefix(prefix),
              url.utf8.allSatisfy({ $0 >= 0x21 && $0 <= 0x7E }) else {
            return nil
        }
        let rest = url.dropFirst(prefix.count)
        guard let slashIdx = rest.firstIndex(of: "/") else { return nil }
        let authority = String(rest[..<slashIdx])
        let path = String(rest[slashIdx...])
        guard !authority.isEmpty, path == "/mcp" else { return nil }
        if authority.contains("@") || authority.contains("?") || authority.contains("#")
            || authority.contains("[") || authority.contains("]") {
            return nil
        }

        let host: String
        let port: Int
        if let colonIdx = authority.firstIndex(of: ":") {
            let afterColon = authority.index(after: colonIdx)
            guard authority[afterColon...].firstIndex(of: ":") == nil else { return nil }
            host = String(authority[..<colonIdx])
            let portStr = String(authority[afterColon...])
            guard !portStr.isEmpty,
                  portStr.count <= 5,
                  portStr.first != "0",
                  portStr.utf8.allSatisfy({ (48...57).contains($0) }),
                  let parsedPort = Int(portStr),
                  (1...65535).contains(parsedPort),
                  parsedPort != 443 else {
                return nil
            }
            port = parsedPort
        } else {
            host = authority
            port = 443
        }

        guard LANDeviceCandidate.hostname(host) == host else { return nil }
        let endpoint = LANEndpoint(host: host, port: port)
        guard LANGrantTrigger.endpoint(forURL: url) == endpoint,
              LANCertificatePinStore.canonicalURL(for: endpoint) == url else {
            return nil
        }
        return endpoint
    }
}
