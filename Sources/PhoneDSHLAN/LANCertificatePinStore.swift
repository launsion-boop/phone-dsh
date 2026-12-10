// SPDX-License-Identifier: MIT
import CryptoKit
import Foundation
import Security

/// An RFC 7469 `pin-sha256` value (`sha256/<44-char RFC 4648 §4 padded Base64>`).
public struct LANCertificatePin: Hashable, Codable, Sendable, CustomStringConvertible {
    public static let prefix = "sha256/"
    public static let encodedDigestLength = 44
    public static let digestByteCount = 32

    public let value: String
    public let digest: Data

    public var description: String { value }

    public init?(_ raw: String) {
        guard raw.hasPrefix(Self.prefix) else { return nil }
        let encoded = String(raw.dropFirst(Self.prefix.count))
        guard encoded.utf8.count == Self.encodedDigestLength else { return nil }
        let bytes = Array(encoded.utf8)
        guard bytes.last == 61 /* '=' */ else { return nil }
        for index in 0..<(bytes.count - 1) {
            guard Self.isStandardBase64Digit(bytes[index]) else { return nil }
        }
        guard let decoded = Data(base64Encoded: encoded),
              decoded.count == Self.digestByteCount,
              decoded.base64EncodedString() == encoded else {
            return nil
        }
        self.value = raw
        self.digest = decoded
    }

    public init?(spkiDER: Data) {
        guard !spkiDER.isEmpty else { return nil }
        let hash = Data(SHA256.hash(data: spkiDER))
        let encoded = hash.base64EncodedString()
        self.value = Self.prefix + encoded
        self.digest = hash
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.singleValueContainer()
        let raw = try container.decode(String.self)
        guard let parsed = Self(raw) else {
            throw DecodingError.dataCorruptedError(in: container, debugDescription: "Invalid SPKI SHA-256 pin")
        }
        self = parsed
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.singleValueContainer()
        try container.encode(value)
    }

    private static func isStandardBase64Digit(_ byte: UInt8) -> Bool {
        (65...90).contains(byte) ||   // A-Z
        (97...122).contains(byte) ||  // a-z
        (48...57).contains(byte) ||   // 0-9
        byte == 43 ||                 // '+'
        byte == 47                    // '/'
    }
}

/// Enrolled pin set for one canonical LAN MCP endpoint (`https://H[:port]/mcp`).
public struct LANCertificatePinEntry: Equatable, Codable, Sendable {
    public let url: String
    public let host: String
    public let port: Int
    public let pins: [LANCertificatePin]
    public let enrolledAt: Date

    public var endpoint: LANEndpoint { LANEndpoint(host: host, port: port) }

    public init(url: String, host: String, port: Int, pins: [LANCertificatePin], enrolledAt: Date) {
        self.url = url
        self.host = host
        self.port = port
        self.pins = pins
        self.enrolledAt = enrolledAt
    }
}

/// Enrollment and storage failures for LAN certificate pins (never contain secret material).
public enum LANCertificatePinError: Error, Equatable, LocalizedError, Sendable {
    case invalidURL
    case invalidPinSet
    case storageUnavailable

    public var errorDescription: String? {
        switch self {
        case .invalidURL:
            return "Invalid canonical LAN MCP URL"
        case .invalidPinSet:
            return "LAN certificate pinning requires 1 or 2 distinct sha256/ SPKI pins"
        case .storageUnavailable:
            return "LAN certificate pin storage is unavailable"
        }
    }
}

/// Non-secret diagnostic codes emitted by pin verification (`spec/device/v1/lan-mcp.md`).
public enum LANCertificatePinDiagnostic: String, Equatable, Sendable {
    case tlsHostnameInvalid = "tls_hostname_invalid"
    case tlsChainMissing = "tls_chain_missing"
    case tlsCertificateExpired = "tls_certificate_expired"
    case tlsNameMismatch = "tls_name_mismatch"
    case tlsEKUInvalid = "tls_eku_invalid"
    case tlsPinMismatch = "tls_pin_mismatch"
}

/// Outcome of evaluating a TLS server certificate against enrolled LAN pins.
public enum LANCertificatePinDecision: Equatable, Sendable {
    case useSystemTrust
    case acceptPinned(pin: LANCertificatePin)
    case reject(LANCertificatePinDiagnostic)
}

/// Thread-safe per-device SPKI SHA-256 pin store keyed by canonical `(host, port)`.
public final class LANCertificatePinStore: @unchecked Sendable {
    public static let shared = LANCertificatePinStore()
    public static let storageKey = "phone-dsh.lan-mcp.certificate-pins.v1"
    public static let maxPinsPerEndpoint = 2

    private let defaults: UserDefaults
    private let lock = NSLock()

    public init(defaults: UserDefaults = .standard) {
        self.defaults = defaults
    }

    @discardableResult
    public func enroll(url: String, pins: [LANCertificatePin], now: Date = Date()) throws -> LANCertificatePinEntry {
        guard let endpoint = LANGrantTrigger.endpoint(forURL: url) else {
            throw LANCertificatePinError.invalidURL
        }
        guard (1...Self.maxPinsPerEndpoint).contains(pins.count), Set(pins).count == pins.count else {
            throw LANCertificatePinError.invalidPinSet
        }
        let canonicalURL = Self.canonicalURL(for: endpoint)
        let entry = LANCertificatePinEntry(
            url: canonicalURL,
            host: endpoint.host,
            port: endpoint.port,
            pins: pins,
            enrolledAt: now
        )
        try lock.withLock {
            var entries = loadLocked()
            entries[Self.key(for: endpoint)] = entry
            try saveLocked(entries)
        }
        return entry
    }

    @discardableResult
    public func enroll(url: String, pinStrings: [String], now: Date = Date()) throws -> LANCertificatePinEntry {
        var parsed: [LANCertificatePin] = []
        parsed.reserveCapacity(pinStrings.count)
        for raw in pinStrings {
            guard let pin = LANCertificatePin(raw) else {
                throw LANCertificatePinError.invalidPinSet
            }
            parsed.append(pin)
        }
        return try enroll(url: url, pins: parsed, now: now)
    }

    public func pins(forHost host: String, port: Int = 443) -> [LANCertificatePin]? {
        entry(forHost: host, port: port)?.pins
    }

    public func pins(forURL url: String) -> [LANCertificatePin]? {
        entry(forURL: url)?.pins
    }

    public func entry(forURL url: String) -> LANCertificatePinEntry? {
        guard let endpoint = LANGrantTrigger.endpoint(forURL: url) else { return nil }
        return entry(forHost: endpoint.host, port: endpoint.port)
    }

    public func entry(forHost host: String, port: Int = 443) -> LANCertificatePinEntry? {
        let normalizedPort = port <= 0 ? 443 : port
        guard (1...65535).contains(normalizedPort),
              LANDeviceCandidate.hostname(host) == host else {
            return nil
        }
        let endpoint = LANEndpoint(host: host, port: normalizedPort)
        return lock.withLock { loadLocked()[Self.key(for: endpoint)] }
    }

    public func allEntries() -> [LANCertificatePinEntry] {
        lock.withLock {
            loadLocked().values.sorted { lhs, rhs in
                if lhs.host != rhs.host { return lhs.host < rhs.host }
                return lhs.port < rhs.port
            }
        }
    }

    @discardableResult
    public func forget(url: String) -> Bool {
        guard let endpoint = LANGrantTrigger.endpoint(forURL: url) else { return false }
        return forget(host: endpoint.host, port: endpoint.port)
    }

    @discardableResult
    public func forget(host: String, port: Int = 443) -> Bool {
        let normalizedPort = port <= 0 ? 443 : port
        guard (1...65535).contains(normalizedPort),
              LANDeviceCandidate.hostname(host) == host else {
            return false
        }
        let endpoint = LANEndpoint(host: host, port: normalizedPort)
        return lock.withLock {
            var entries = loadLocked()
            guard entries.removeValue(forKey: Self.key(for: endpoint)) != nil else { return false }
            if entries.isEmpty {
                defaults.removeObject(forKey: Self.storageKey)
            } else {
                try? saveLocked(entries)
            }
            return true
        }
    }

    public func clear() {
        lock.withLock {
            defaults.removeObject(forKey: Self.storageKey)
        }
    }

    public static func canonicalURL(for endpoint: LANEndpoint) -> String {
        if endpoint.port == 443 {
            return "https://\(endpoint.host)/mcp"
        }
        return "https://\(endpoint.host):\(endpoint.port)/mcp"
    }

    private static func key(for endpoint: LANEndpoint) -> String {
        "\(endpoint.host):\(endpoint.port)"
    }

    private static var encoder: JSONEncoder {
        let encoder = JSONEncoder()
        encoder.dateEncodingStrategy = .secondsSince1970
        encoder.outputFormatting = [.sortedKeys]
        return encoder
    }

    private static var decoder: JSONDecoder {
        let decoder = JSONDecoder()
        decoder.dateDecodingStrategy = .secondsSince1970
        return decoder
    }

    private func loadLocked() -> [String: LANCertificatePinEntry] {
        guard let data = defaults.data(forKey: Self.storageKey),
              let decoded = try? Self.decoder.decode([LANCertificatePinEntry].self, from: data) else {
            return [:]
        }
        var result: [String: LANCertificatePinEntry] = [:]
        for entry in decoded {
            guard (1...65535).contains(entry.port),
                  LANDeviceCandidate.hostname(entry.host) == entry.host,
                  (1...Self.maxPinsPerEndpoint).contains(entry.pins.count),
                  Set(entry.pins).count == entry.pins.count else {
                continue
            }
            let endpoint = LANEndpoint(host: entry.host, port: entry.port)
            let canonicalURL = Self.canonicalURL(for: endpoint)
            guard entry.url == canonicalURL else { continue }
            result[Self.key(for: endpoint)] = entry
        }
        return result
    }

    private func saveLocked(_ entries: [String: LANCertificatePinEntry]) throws {
        let ordered = entries.values.sorted { lhs, rhs in
            if lhs.host != rhs.host { return lhs.host < rhs.host }
            return lhs.port < rhs.port
        }
        guard let data = try? Self.encoder.encode(ordered) else {
            throw LANCertificatePinError.storageUnavailable
        }
        defaults.set(data, forKey: Self.storageKey)
    }
}

/// Pure pin-enforcing TLS evaluator (`spec/device/v1/lan-mcp.md` §TLS trust model).
public struct LANCertificatePinEvaluator: Sendable {
    private let store: LANCertificatePinStore
    private let now: @Sendable () -> Date

    public init(store: LANCertificatePinStore = .shared, now: @escaping @Sendable () -> Date = { Date() }) {
        self.store = store
        self.now = now
    }

    public func evaluate(leafCertificateDER: Data?, host: String, port: Int = 443) -> LANCertificatePinDecision {
        let normalizedPort = port <= 0 ? 443 : port
        guard (1...65535).contains(normalizedPort),
              LANDeviceCandidate.hostname(host) == host else {
            return .reject(.tlsHostnameInvalid)
        }
        guard let enrolledPins = store.pins(forHost: host, port: normalizedPort) else {
            return .useSystemTrust
        }
        guard let der = leafCertificateDER, !der.isEmpty,
              let certificate = try? X509LeafCertificate(der: der) else {
            return .reject(.tlsChainMissing)
        }
        let currentDate = now()
        guard currentDate >= certificate.notBefore, currentDate <= certificate.notAfter else {
            return .reject(.tlsCertificateExpired)
        }
        guard certificate.matchesExactDNSName(host) else {
            return .reject(.tlsNameMismatch)
        }
        if certificate.hasExtendedKeyUsage, !certificate.allowsServerAuth {
            return .reject(.tlsEKUInvalid)
        }
        guard let leafPin = LANCertificatePin(spkiDER: certificate.spkiDER),
              enrolledPins.contains(leafPin) else {
            return .reject(.tlsPinMismatch)
        }
        return .acceptPinned(pin: leafPin)
    }

    public func evaluate(serverTrust: SecTrust, host: String, port: Int = 443) -> LANCertificatePinDecision {
        let leafDER = Self.leafCertificateDER(from: serverTrust)
        return evaluate(leafCertificateDER: leafDER, host: host, port: port)
    }

    public static func leafCertificateDER(from serverTrust: SecTrust) -> Data? {
        guard let chain = SecTrustCopyCertificateChain(serverTrust) as? [SecCertificate],
              let leaf = chain.first else {
            return nil
        }
        return SecCertificateCopyData(leaf) as Data
    }

    public static func spkiPin(forCertificateDER der: Data) -> LANCertificatePin? {
        guard let certificate = try? X509LeafCertificate(der: der) else { return nil }
        return LANCertificatePin(spkiDER: certificate.spkiDER)
    }
}

/// `URLSession` delegate enforcing per-device SPKI pinning with TLS 1.2+ and no HTTP redirects.
public final class LANCertificatePinSessionDelegate: NSObject, URLSessionTaskDelegate, @unchecked Sendable {
    private let evaluator: LANCertificatePinEvaluator
    private let lock = NSLock()
    private var _lastDiagnostic: LANCertificatePinDiagnostic?

    public var lastDiagnostic: LANCertificatePinDiagnostic? {
        lock.withLock { _lastDiagnostic }
    }

    public init(evaluator: LANCertificatePinEvaluator = LANCertificatePinEvaluator()) {
        self.evaluator = evaluator
        super.init()
    }

    public static func makeSessionConfiguration() -> URLSessionConfiguration {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.tlsMinimumSupportedProtocolVersion = .TLSv12
        configuration.httpShouldSetCookies = false
        configuration.urlCredentialStorage = nil
        configuration.requestCachePolicy = .reloadIgnoringLocalCacheData
        return configuration
    }

    public func urlSession(
        _ session: URLSession,
        didReceive challenge: URLAuthenticationChallenge,
        completionHandler: @escaping (URLSession.AuthChallengeDisposition, URLCredential?) -> Void
    ) {
        guard challenge.protectionSpace.authenticationMethod == NSURLAuthenticationMethodServerTrust else {
            completionHandler(.performDefaultHandling, nil)
            return
        }
        let host = challenge.protectionSpace.host
        let rawPort = challenge.protectionSpace.port
        let port = rawPort <= 0 ? 443 : rawPort
        guard let serverTrust = challenge.protectionSpace.serverTrust else {
            recordDiagnostic(.tlsChainMissing)
            completionHandler(.cancelAuthenticationChallenge, nil)
            return
        }
        switch evaluator.evaluate(serverTrust: serverTrust, host: host, port: port) {
        case .useSystemTrust:
            recordDiagnostic(nil)
            completionHandler(.performDefaultHandling, nil)
        case .acceptPinned:
            recordDiagnostic(nil)
            completionHandler(.useCredential, URLCredential(trust: serverTrust))
        case .reject(let diagnostic):
            recordDiagnostic(diagnostic)
            completionHandler(.cancelAuthenticationChallenge, nil)
        }
    }

    /// Task-level authentication challenge hook so `URLSession.bytes(for:)` / task-delegate
    /// APIs enforce the exact same per-device SPKI pin policy as session-level challenges.
    public func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        didReceive challenge: URLAuthenticationChallenge,
        completionHandler: @escaping (URLSession.AuthChallengeDisposition, URLCredential?) -> Void
    ) {
        urlSession(session, didReceive: challenge, completionHandler: completionHandler)
    }

    /// `lan-mcp.md`: never redirect requests containing bearer credentials.
    public func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest,
        completionHandler: @escaping (URLRequest?) -> Void
    ) {
        completionHandler(nil)
    }

    private func recordDiagnostic(_ diagnostic: LANCertificatePinDiagnostic?) {
        lock.withLock { _lastDiagnostic = diagnostic }
    }
}

// MARK: - Strict X.509 DER Leaf Parser

internal struct X509LeafCertificate: Sendable {
    let spkiDER: Data
    let notBefore: Date
    let notAfter: Date
    let dnsNames: [String]
    let hasExtendedKeyUsage: Bool
    let allowsServerAuth: Bool

    private static let oidSubjectAltName: [UInt8] = [0x55, 0x1D, 0x11]
    private static let oidExtendedKeyUsage: [UInt8] = [0x55, 0x1D, 0x25]
    private static let oidServerAuth: [UInt8] = [0x2B, 0x06, 0x01, 0x05, 0x05, 0x07, 0x03, 0x01]

    init(der: Data) throws {
        var topReader = DERReader(bytes: Array(der))
        let certNode = try topReader.readTLV(expectedTag: 0x30)
        guard topReader.isAtEnd else { throw DERError.trailingBytes }

        var certBody = DERReader(bytes: certNode.content)
        let tbsNode = try certBody.readTLV(expectedTag: 0x30)
        _ = try certBody.readTLV(expectedTag: 0x30) // signatureAlgorithm
        _ = try certBody.readTLV(expectedTag: 0x03) // signatureValue
        guard certBody.isAtEnd else { throw DERError.trailingBytes }

        var tbs = DERReader(bytes: tbsNode.content)
        if tbs.peekTag() == 0xA0 {
            _ = try tbs.readTLV(expectedTag: 0xA0) // optional version [0]
        }
        _ = try tbs.readTLV(expectedTag: 0x02) // serialNumber
        _ = try tbs.readTLV(expectedTag: 0x30) // signature
        _ = try tbs.readTLV(expectedTag: 0x30) // issuer

        let validityNode = try tbs.readTLV(expectedTag: 0x30)
        var validity = DERReader(bytes: validityNode.content)
        let notBeforeNode = try validity.readTLV()
        let notAfterNode = try validity.readTLV()
        guard validity.isAtEnd else { throw DERError.trailingBytes }
        let notBefore = try Self.parseASN1Time(tag: notBeforeNode.tag, bytes: notBeforeNode.content)
        let notAfter = try Self.parseASN1Time(tag: notAfterNode.tag, bytes: notAfterNode.content)

        _ = try tbs.readTLV(expectedTag: 0x30) // subject

        let spkiNode = try tbs.readTLV(expectedTag: 0x30)
        let spkiDER = Data(spkiNode.raw)

        // Optional issuerUniqueID [1] (IMPLICIT BIT STRING: 0x81 or 0xA1)
        if let tag = tbs.peekTag(), tag == 0x81 || tag == 0xA1 {
            _ = try tbs.readTLV()
        }
        // Optional subjectUniqueID [2] (IMPLICIT BIT STRING: 0x82 or 0xA2)
        if let tag = tbs.peekTag(), tag == 0x82 || tag == 0xA2 {
            _ = try tbs.readTLV()
        }

        var dnsNames: [String] = []
        var hasEKU = false
        var allowsServerAuth = false
        var seenSAN = false

        if let tag = tbs.peekTag(), tag == 0xA3 {
            let extWrapper = try tbs.readTLV(expectedTag: 0xA3)
            var wrapperReader = DERReader(bytes: extWrapper.content)
            let extSequence = try wrapperReader.readTLV(expectedTag: 0x30)
            guard wrapperReader.isAtEnd else { throw DERError.trailingBytes }

            var extensionsReader = DERReader(bytes: extSequence.content)
            while !extensionsReader.isAtEnd {
                let extNode = try extensionsReader.readTLV(expectedTag: 0x30)
                var ext = DERReader(bytes: extNode.content)
                let oidNode = try ext.readTLV(expectedTag: 0x06)
                if ext.peekTag() == 0x01 {
                    let criticalNode = try ext.readTLV(expectedTag: 0x01)
                    guard criticalNode.content.count == 1,
                          criticalNode.content[0] == 0x00 || criticalNode.content[0] == 0xFF else {
                        throw DERError.malformed
                    }
                }
                let valueNode = try ext.readTLV(expectedTag: 0x04)
                guard ext.isAtEnd else { throw DERError.trailingBytes }

                if oidNode.content == Self.oidSubjectAltName {
                    guard !seenSAN else { throw DERError.duplicateExtension }
                    seenSAN = true
                    dnsNames = try Self.parseSAN(valueNode.content)
                } else if oidNode.content == Self.oidExtendedKeyUsage {
                    guard !hasEKU else { throw DERError.duplicateExtension }
                    hasEKU = true
                    allowsServerAuth = try Self.parseEKUAllowsServerAuth(valueNode.content)
                }
            }
        }
        guard tbs.isAtEnd else { throw DERError.trailingBytes }

        self.spkiDER = spkiDER
        self.notBefore = notBefore
        self.notAfter = notAfter
        self.dnsNames = dnsNames
        self.hasExtendedKeyUsage = hasEKU
        self.allowsServerAuth = allowsServerAuth
    }

    func matchesExactDNSName(_ canonicalHost: String) -> Bool {
        dnsNames.contains { raw in
            guard !raw.isEmpty,
                  !raw.contains("*"),
                  !raw.hasSuffix("."),
                  raw.utf8.allSatisfy({ $0 < 128 }) else {
                return false
            }
            return raw.lowercased() == canonicalHost
        }
    }

    private static func parseSAN(_ bytes: [UInt8]) throws -> [String] {
        var outer = DERReader(bytes: bytes)
        let seq = try outer.readTLV(expectedTag: 0x30)
        guard outer.isAtEnd else { throw DERError.trailingBytes }
        var namesReader = DERReader(bytes: seq.content)
        var result: [String] = []
        while !namesReader.isAtEnd {
            let gn = try namesReader.readTLV()
            if gn.tag == 0x82 {
                guard gn.content.allSatisfy({ $0 < 128 }),
                      let text = String(bytes: gn.content, encoding: .ascii) else {
                    throw DERError.malformed
                }
                result.append(text)
            }
        }
        return result
    }

    private static func parseEKUAllowsServerAuth(_ bytes: [UInt8]) throws -> Bool {
        var outer = DERReader(bytes: bytes)
        let seq = try outer.readTLV(expectedTag: 0x30)
        guard outer.isAtEnd else { throw DERError.trailingBytes }
        var oidsReader = DERReader(bytes: seq.content)
        guard !oidsReader.isAtEnd else { throw DERError.malformed }
        var foundServerAuth = false
        while !oidsReader.isAtEnd {
            let oid = try oidsReader.readTLV(expectedTag: 0x06)
            if oid.content == Self.oidServerAuth {
                foundServerAuth = true
            }
        }
        return foundServerAuth
    }

    private static func parseASN1Time(tag: UInt8, bytes: [UInt8]) throws -> Date {
        let year: Int
        let startIndex: Int
        switch tag {
        case 0x17: // UTCTime: YYMMDDHHMMSSZ (RFC 5280 §4.1.2.5.1)
            guard bytes.count == 13, bytes[12] == 90 /* 'Z' */ else { throw DERError.malformed }
            let yy = try parseTwoDigits(bytes[0], bytes[1])
            year = yy >= 50 ? (1900 + yy) : (2000 + yy)
            startIndex = 2
        case 0x18: // GeneralizedTime: YYYYMMDDHHMMSSZ (RFC 5280 §4.1.2.5.2)
            guard bytes.count == 15, bytes[14] == 90 /* 'Z' */ else { throw DERError.malformed }
            let hi = try parseTwoDigits(bytes[0], bytes[1])
            let lo = try parseTwoDigits(bytes[2], bytes[3])
            year = hi * 100 + lo
            startIndex = 4
        default:
            throw DERError.unexpectedTag
        }

        let month = try parseTwoDigits(bytes[startIndex], bytes[startIndex + 1])
        let day = try parseTwoDigits(bytes[startIndex + 2], bytes[startIndex + 3])
        let hour = try parseTwoDigits(bytes[startIndex + 4], bytes[startIndex + 5])
        let minute = try parseTwoDigits(bytes[startIndex + 6], bytes[startIndex + 7])
        let second = try parseTwoDigits(bytes[startIndex + 8], bytes[startIndex + 9])

        guard (1...12).contains(month),
              (1...31).contains(day),
              (0...23).contains(hour),
              (0...59).contains(minute),
              (0...59).contains(second) else {
            throw DERError.malformed
        }

        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = TimeZone(secondsFromGMT: 0)!
        var components = DateComponents()
        components.calendar = calendar
        components.timeZone = calendar.timeZone
        components.year = year
        components.month = month
        components.day = day
        components.hour = hour
        components.minute = minute
        components.second = second
        guard let date = calendar.date(from: components) else { throw DERError.malformed }
        let verified = calendar.dateComponents([.year, .month, .day, .hour, .minute, .second], from: date)
        guard verified.year == year, verified.month == month, verified.day == day,
              verified.hour == hour, verified.minute == minute, verified.second == second else {
            throw DERError.malformed
        }
        return date
    }

    private static func parseTwoDigits(_ a: UInt8, _ b: UInt8) throws -> Int {
        guard (48...57).contains(a), (48...57).contains(b) else { throw DERError.malformed }
        return Int(a - 48) * 10 + Int(b - 48)
    }
}

private enum DERError: Error {
    case truncated
    case unexpectedTag
    case indefiniteLength
    case nonMinimalLength
    case trailingBytes
    case duplicateExtension
    case malformed
}

private struct DERTLV {
    let tag: UInt8
    let raw: [UInt8]
    let content: [UInt8]
}

private struct DERReader {
    private let bytes: [UInt8]
    private var offset: Int = 0

    init(bytes: [UInt8]) {
        self.bytes = bytes
    }

    var isAtEnd: Bool { offset == bytes.count }

    func peekTag() -> UInt8? {
        offset < bytes.count ? bytes[offset] : nil
    }

    mutating func readTLV(expectedTag: UInt8? = nil) throws -> DERTLV {
        let start = offset
        guard offset < bytes.count else { throw DERError.truncated }
        let tag = bytes[offset]
        offset += 1
        // High-tag-number form is not used in X.509 certificate structures we accept.
        guard (tag & 0x1F) != 0x1F else { throw DERError.malformed }
        if let expectedTag, tag != expectedTag {
            throw DERError.unexpectedTag
        }
        guard offset < bytes.count else { throw DERError.truncated }
        let firstLength = bytes[offset]
        offset += 1

        let contentLength: Int
        if (firstLength & 0x80) == 0 {
            contentLength = Int(firstLength)
        } else {
            let count = Int(firstLength & 0x7F)
            if count == 0 { throw DERError.indefiniteLength }
            guard count <= 4, offset + count <= bytes.count else { throw DERError.truncated }
            guard bytes[offset] != 0x00 else { throw DERError.nonMinimalLength }
            var value = 0
            for _ in 0..<count {
                value = (value << 8) | Int(bytes[offset])
                offset += 1
            }
            guard value >= 128 else { throw DERError.nonMinimalLength }
            contentLength = value
        }

        guard contentLength >= 0, contentLength <= bytes.count - offset else {
            throw DERError.truncated
        }
        let contentStart = offset
        let contentEnd = contentStart + contentLength
        offset = contentEnd
        return DERTLV(
            tag: tag,
            raw: Array(bytes[start..<contentEnd]),
            content: Array(bytes[contentStart..<contentEnd])
        )
    }
}
