// SPDX-License-Identifier: MIT
// Thin Metalio E-Ink 4 Plus adapter over `PhoneDSHLAN.OpenDeviceLANClient`
// (`spec/device/v1/metalio-elf-app.md` §3.2–§3.3, `spec/device/v1/open-device.md`,
//  `spec/device/v1/lan-mcp.md`).
//
// All `open-device-v1` transport, strict fail-closed RFC 7469 SPKI pinning,
// Keychain-only Bearer token persistence (with transparent legacy migration),
// MCP JSON-RPC framing, and `device.meta` validation live in `PhoneDSHLAN`.
import Foundation
import PhoneDSHBot
import PhoneDSHLAN
import Security

/// Parsed metadata from `device.meta` on an `open-device-v1` Metalio device.
typealias MetalioOpenDeviceMeta = OpenDeviceMeta

/// Shared Keychain Bearer token store (transparently migrates legacy Metalio Keychain items).
typealias MetalioOpenDeviceTokenStore = OpenDeviceTokenStore

/// Snapshot + optional `device.meta` returned by an `open-device-v1` probe.
struct MetalioOpenDeviceProbeResult: Sendable, Equatable {
    let snapshot: MetalioDeviceSnapshot
    let meta: MetalioOpenDeviceMeta?
    /// Device-supplied Bot skills (`spec/device/v1/device-skills.md` §5); empty when the
    /// firmware does not list `device.skills` or the fetch fails.
    var skills: [DeviceSkill] = []
}

/// Active `pdsh-lan-pair-v1` pairing session (`spec/device/v1/open-device.md` §2.3.1).
/// Holds the 128-bit `pairSecret` and the unverified `candidatePin` strictly in memory until the
/// user taps "允许" on the device and `/pair/poll` returns an approved enrollment bundle.
struct MetalioLanPairingSession: Sendable, Equatable {
    let host: String
    let port: Int
    let candidatePin: String
    let pairSecret: String
    let expiresIn: Int

    var endpointURL: String {
        port == 443 ? "https://\(host)/mcp" : "https://\(host):\(port)/mcp"
    }
}

/// Outcome of one `POST /pair/poll` round-trip (`pdsh-lan-pair-v1` §2.3.1).
enum MetalioLanPairingPollOutcome: Sendable, Equatable {
    case pending
    case approved(MetalioEnrollmentBundle)
    case denied
    case expired
}

// MARK: - Pairing-Only TLS Delegates (`pdsh-lan-pair-v1` §3.3)

/// Dedicated **pairing-only** `URLSessionTaskDelegate` used exclusively for `POST /pair/request`.
///
/// Validates TLS 1.2+ leaf certificate DER presence, exact SAN `dNSName == host` (no wildcards,
/// no Subject CN), validity period (`notBefore <= now <= notAfter`), and `id-kp-serverAuth` EKU
/// (when EKU is present), then extracts `candidatePin` via `LANCertificatePinEvaluator.spkiPin`.
/// Fails closed on any mismatch or HTTP 3xx redirect and **NEVER** persists `candidatePin` into
/// `LANCertificatePinStore`.
final class MetalioPairingProbeSessionDelegate: NSObject, URLSessionTaskDelegate, @unchecked Sendable {
    private let expectedHost: String
    private let expectedPort: Int
    private let now: @Sendable () -> Date
    private let lock = NSLock()
    private var _candidatePin: String?
    private var _lastDiagnostic: LANCertificatePinDiagnostic?

    var candidatePin: String? {
        lock.withLock { _candidatePin }
    }

    var lastDiagnostic: LANCertificatePinDiagnostic? {
        lock.withLock { _lastDiagnostic }
    }

    init(
        expectedHost: String,
        expectedPort: Int,
        now: @escaping @Sendable () -> Date = { Date() }
    ) {
        self.expectedHost = expectedHost
        self.expectedPort = expectedPort <= 0 ? 443 : expectedPort
        self.now = now
        super.init()
    }

    func urlSession(
        _ session: URLSession,
        didReceive challenge: URLAuthenticationChallenge,
        completionHandler: @escaping (URLSession.AuthChallengeDisposition, URLCredential?) -> Void
    ) {
        let space = challenge.protectionSpace
        guard space.authenticationMethod == NSURLAuthenticationMethodServerTrust else {
            recordResult(pin: nil, diagnostic: nil)
            completionHandler(.cancelAuthenticationChallenge, nil)
            return
        }
        let normalizedPort = space.port <= 0 ? 443 : space.port
        guard space.host == expectedHost, normalizedPort == expectedPort else {
            recordResult(pin: nil, diagnostic: .tlsNameMismatch)
            completionHandler(.cancelAuthenticationChallenge, nil)
            return
        }
        guard let serverTrust = space.serverTrust,
              let leafDER = LANCertificatePinEvaluator.leafCertificateDER(from: serverTrust),
              !leafDER.isEmpty else {
            recordResult(pin: nil, diagnostic: .tlsChainMissing)
            completionHandler(.cancelAuthenticationChallenge, nil)
            return
        }
        switch MetalioPairingX509Validator.validateLeaf(
            leafDER: leafDER,
            expectedHost: expectedHost,
            expectedPort: expectedPort,
            now: now()
        ) {
        case .success(let pin):
            // Prevent TLS renegotiation from swapping the observed leaf key mid-request.
            let accepted = lock.withLock { () -> Bool in
                if let existing = _candidatePin {
                    if existing != pin.value {
                        _lastDiagnostic = .tlsPinMismatch
                        return false
                    }
                } else {
                    _candidatePin = pin.value
                }
                _lastDiagnostic = nil
                return true
            }
            if accepted {
                completionHandler(.useCredential, URLCredential(trust: serverTrust))
            } else {
                completionHandler(.cancelAuthenticationChallenge, nil)
            }
        case .failure(let diagnostic):
            recordResult(pin: nil, diagnostic: diagnostic)
            completionHandler(.cancelAuthenticationChallenge, nil)
        }
    }

    func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        didReceive challenge: URLAuthenticationChallenge,
        completionHandler: @escaping (URLSession.AuthChallengeDisposition, URLCredential?) -> Void
    ) {
        urlSession(session, didReceive: challenge, completionHandler: completionHandler)
    }

    /// Strict fail-closed: pairing requests MUST NEVER follow HTTP 3xx redirects.
    func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest,
        completionHandler: @escaping (URLRequest?) -> Void
    ) {
        completionHandler(nil)
    }

    private func recordResult(pin: String?, diagnostic: LANCertificatePinDiagnostic?) {
        lock.withLock {
            if let pin { _candidatePin = pin }
            _lastDiagnostic = diagnostic
        }
    }
}

/// Strict fail-closed single-pin `URLSessionTaskDelegate` used exclusively for `POST /pair/poll`.
/// Pins TLS 1.2+ exclusively to `expectedPin` (no OS trust fallback, no redirects, never touches
/// `LANCertificatePinStore`).
private final class MetalioPairingSinglePinSessionDelegate: NSObject, URLSessionTaskDelegate, @unchecked Sendable {
    private let expectedHost: String
    private let expectedPort: Int
    private let expectedPin: String
    private let now: @Sendable () -> Date
    private let lock = NSLock()
    private var _lastDiagnostic: LANCertificatePinDiagnostic?

    var lastDiagnostic: LANCertificatePinDiagnostic? {
        lock.withLock { _lastDiagnostic }
    }

    init(
        expectedHost: String,
        expectedPort: Int,
        expectedPin: String,
        now: @escaping @Sendable () -> Date = { Date() }
    ) {
        self.expectedHost = expectedHost
        self.expectedPort = expectedPort <= 0 ? 443 : expectedPort
        self.expectedPin = expectedPin
        self.now = now
        super.init()
    }

    func urlSession(
        _ session: URLSession,
        didReceive challenge: URLAuthenticationChallenge,
        completionHandler: @escaping (URLSession.AuthChallengeDisposition, URLCredential?) -> Void
    ) {
        let space = challenge.protectionSpace
        guard space.authenticationMethod == NSURLAuthenticationMethodServerTrust else {
            recordDiagnostic(nil)
            completionHandler(.cancelAuthenticationChallenge, nil)
            return
        }
        let normalizedPort = space.port <= 0 ? 443 : space.port
        guard space.host == expectedHost, normalizedPort == expectedPort else {
            recordDiagnostic(.tlsNameMismatch)
            completionHandler(.cancelAuthenticationChallenge, nil)
            return
        }
        guard let serverTrust = space.serverTrust,
              let leafDER = LANCertificatePinEvaluator.leafCertificateDER(from: serverTrust),
              !leafDER.isEmpty else {
            recordDiagnostic(.tlsChainMissing)
            completionHandler(.cancelAuthenticationChallenge, nil)
            return
        }
        switch MetalioPairingX509Validator.validateLeaf(
            leafDER: leafDER,
            expectedHost: expectedHost,
            expectedPort: expectedPort,
            now: now()
        ) {
        case .success(let pin):
            guard pin.value == expectedPin else {
                recordDiagnostic(.tlsPinMismatch)
                completionHandler(.cancelAuthenticationChallenge, nil)
                return
            }
            recordDiagnostic(nil)
            completionHandler(.useCredential, URLCredential(trust: serverTrust))
        case .failure(let diagnostic):
            recordDiagnostic(diagnostic)
            completionHandler(.cancelAuthenticationChallenge, nil)
        }
    }

    func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        didReceive challenge: URLAuthenticationChallenge,
        completionHandler: @escaping (URLSession.AuthChallengeDisposition, URLCredential?) -> Void
    ) {
        urlSession(session, didReceive: challenge, completionHandler: completionHandler)
    }

    /// Strict fail-closed: pairing poll requests MUST NEVER follow HTTP 3xx redirects.
    func urlSession(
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

/// Pure in-memory X.509 DER leaf certificate validator matching `spec/device/v1/lan-mcp.md`
/// and `spec/device/v1/metalio-elf-app.md` §3.3 (validity window, exact SAN `dNSName`,
/// `id-kp-serverAuth` EKU if present, and RFC 7469 SPKI SHA-256 extraction via
/// `LANCertificatePinEvaluator.spkiPin(forCertificateDER:)`).
private enum MetalioPairingX509Validator {
    private static let oidSubjectAltName: [UInt8] = [0x55, 0x1D, 0x11]
    private static let oidExtendedKeyUsage: [UInt8] = [0x55, 0x1D, 0x25]
    private static let oidServerAuth: [UInt8] = [0x2B, 0x06, 0x01, 0x05, 0x05, 0x07, 0x03, 0x01]

    enum ValidationResult {
        case success(LANCertificatePin)
        case failure(LANCertificatePinDiagnostic)
    }

    static func validateLeaf(
        leafDER: Data,
        expectedHost: String,
        expectedPort: Int,
        now: Date
    ) -> ValidationResult {
        guard (1...65535).contains(expectedPort),
              LANDeviceCandidate.hostname(expectedHost) == expectedHost else {
            return .failure(.tlsHostnameInvalid)
        }
        guard !leafDER.isEmpty, let cert = try? ParsedLeaf(der: leafDER) else {
            return .failure(.tlsChainMissing)
        }
        guard now >= cert.notBefore, now <= cert.notAfter else {
            return .failure(.tlsCertificateExpired)
        }
        guard cert.matchesExactDNSName(expectedHost) else {
            return .failure(.tlsNameMismatch)
        }
        if cert.hasExtendedKeyUsage, !cert.allowsServerAuth {
            return .failure(.tlsEKUInvalid)
        }
        guard let pin = LANCertificatePinEvaluator.spkiPin(forCertificateDER: leafDER) else {
            return .failure(.tlsPinMismatch)
        }
        return .success(pin)
    }

    private struct ParsedLeaf {
        let notBefore: Date
        let notAfter: Date
        let dnsNames: [String]
        let hasExtendedKeyUsage: Bool
        let allowsServerAuth: Bool

        init(der: Data) throws {
            var top = DERReader(bytes: Array(der))
            let certNode = try top.readTLV(expectedTag: 0x30)
            guard top.isAtEnd else { throw DERError.malformed }

            var body = DERReader(bytes: certNode.content)
            let tbsNode = try body.readTLV(expectedTag: 0x30)
            _ = try body.readTLV(expectedTag: 0x30) // signatureAlgorithm
            _ = try body.readTLV(expectedTag: 0x03) // signatureValue
            guard body.isAtEnd else { throw DERError.malformed }

            var tbs = DERReader(bytes: tbsNode.content)
            if tbs.peekTag() == 0xA0 {
                _ = try tbs.readTLV(expectedTag: 0xA0) // version [0]
            }
            _ = try tbs.readTLV(expectedTag: 0x02) // serialNumber
            _ = try tbs.readTLV(expectedTag: 0x30) // signature
            _ = try tbs.readTLV(expectedTag: 0x30) // issuer

            let validityNode = try tbs.readTLV(expectedTag: 0x30)
            var validity = DERReader(bytes: validityNode.content)
            let nbNode = try validity.readTLV()
            let naNode = try validity.readTLV()
            guard validity.isAtEnd else { throw DERError.malformed }
            let notBefore = try Self.parseASN1Time(tag: nbNode.tag, bytes: nbNode.content)
            let notAfter = try Self.parseASN1Time(tag: naNode.tag, bytes: naNode.content)

            _ = try tbs.readTLV(expectedTag: 0x30) // subject
            _ = try tbs.readTLV(expectedTag: 0x30) // subjectPublicKeyInfo

            if let tag = tbs.peekTag(), tag == 0x81 || tag == 0xA1 {
                _ = try tbs.readTLV()
            }
            if let tag = tbs.peekTag(), tag == 0x82 || tag == 0xA2 {
                _ = try tbs.readTLV()
            }

            var dnsNames: [String] = []
            var hasEKU = false
            var allowsServerAuth = false
            var seenSAN = false

            if tbs.peekTag() == 0xA3 {
                let extWrapper = try tbs.readTLV(expectedTag: 0xA3)
                var wrapperReader = DERReader(bytes: extWrapper.content)
                let extSeq = try wrapperReader.readTLV(expectedTag: 0x30)
                guard wrapperReader.isAtEnd else { throw DERError.malformed }

                var extReader = DERReader(bytes: extSeq.content)
                while !extReader.isAtEnd {
                    let extNode = try extReader.readTLV(expectedTag: 0x30)
                    var ext = DERReader(bytes: extNode.content)
                    let oidNode = try ext.readTLV(expectedTag: 0x06)
                    if ext.peekTag() == 0x01 {
                        let crit = try ext.readTLV(expectedTag: 0x01)
                        guard crit.content.count == 1,
                              crit.content[0] == 0x00 || crit.content[0] == 0xFF else {
                            throw DERError.malformed
                        }
                    }
                    let valNode = try ext.readTLV(expectedTag: 0x04)
                    guard ext.isAtEnd else { throw DERError.malformed }

                    if oidNode.content == MetalioPairingX509Validator.oidSubjectAltName {
                        guard !seenSAN else { throw DERError.malformed }
                        seenSAN = true
                        dnsNames = try Self.parseSAN(valNode.content)
                    } else if oidNode.content == MetalioPairingX509Validator.oidExtendedKeyUsage {
                        guard !hasEKU else { throw DERError.malformed }
                        hasEKU = true
                        allowsServerAuth = try Self.parseEKUAllowsServerAuth(valNode.content)
                    }
                }
            }
            guard tbs.isAtEnd else { throw DERError.malformed }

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
            guard outer.isAtEnd else { throw DERError.malformed }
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
            guard outer.isAtEnd else { throw DERError.malformed }
            var oidsReader = DERReader(bytes: seq.content)
            guard !oidsReader.isAtEnd else { throw DERError.malformed }
            var foundServerAuth = false
            while !oidsReader.isAtEnd {
                let oid = try oidsReader.readTLV(expectedTag: 0x06)
                if oid.content == MetalioPairingX509Validator.oidServerAuth {
                    foundServerAuth = true
                }
            }
            return foundServerAuth
        }

        private static func parseASN1Time(tag: UInt8, bytes: [UInt8]) throws -> Date {
            let year: Int
            let startIndex: Int
            switch tag {
            case 0x17:
                guard bytes.count == 13, bytes[12] == 90 /* 'Z' */ else { throw DERError.malformed }
                let yy = try parseTwoDigits(bytes[0], bytes[1])
                year = yy >= 50 ? (1900 + yy) : (2000 + yy)
                startIndex = 2
            case 0x18:
                guard bytes.count == 15, bytes[14] == 90 /* 'Z' */ else { throw DERError.malformed }
                let hi = try parseTwoDigits(bytes[0], bytes[1])
                let lo = try parseTwoDigits(bytes[2], bytes[3])
                year = hi * 100 + lo
                startIndex = 4
            default:
                throw DERError.malformed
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
        case malformed
    }

    private struct DERTLV {
        let tag: UInt8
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
            guard offset < bytes.count else { throw DERError.malformed }
            let tag = bytes[offset]
            offset += 1
            guard (tag & 0x1F) != 0x1F else { throw DERError.malformed }
            if let expectedTag, tag != expectedTag {
                throw DERError.malformed
            }
            guard offset < bytes.count else { throw DERError.malformed }
            let firstLength = bytes[offset]
            offset += 1

            let contentLength: Int
            if (firstLength & 0x80) == 0 {
                contentLength = Int(firstLength)
            } else {
                let count = Int(firstLength & 0x7F)
                guard count >= 1, count <= 4, offset + count <= bytes.count else {
                    throw DERError.malformed
                }
                guard bytes[offset] != 0x00 else { throw DERError.malformed }
                var value = 0
                for _ in 0..<count {
                    value = (value << 8) | Int(bytes[offset])
                    offset += 1
                }
                guard value >= 128 else { throw DERError.malformed }
                contentLength = value
            }

            guard contentLength >= 0, contentLength <= bytes.count - offset else {
                throw DERError.malformed
            }
            let contentStart = offset
            let contentEnd = contentStart + contentLength
            offset = contentEnd
            return DERTLV(tag: tag, content: Array(bytes[contentStart..<contentEnd]))
        }
    }
}

/// Thin Metalio adapter over `PhoneDSHLAN.OpenDeviceLANClient`.
final class MetalioOpenDeviceClient: Sendable {
    static let shared = MetalioOpenDeviceClient()
    static let mcpProtocolVersion = OpenDeviceLANClient.mcpProtocolVersion
    static let uploadPath = "/metalio/apps/upload"
    static let pairRequestPath = "/pair/request"
    static let pairPollPath = "/pair/poll"
    private static let maxPairResponseBytes = 16_384

    let lanClient: OpenDeviceLANClient
    var pinStore: LANCertificatePinStore { lanClient.pinStore }
    var tokenStore: OpenDeviceTokenStore { lanClient.tokenStore }

    init(lanClient: OpenDeviceLANClient = .shared) {
        self.lanClient = lanClient
    }

    init(
        pinStore: LANCertificatePinStore,
        tokenStore: OpenDeviceTokenStore = .shared
    ) {
        self.lanClient = OpenDeviceLANClient(pinStore: pinStore, tokenStore: tokenStore)
    }

    // MARK: - Enrollment & Credentials

    /// Enrolls SPKI pins into `LANCertificatePinStore` and saves the Bearer token into Keychain.
    /// Rolls back pin enrollment if Keychain storage fails so no partial state remains.
    func enroll(bundle: MetalioEnrollmentBundle) throws {
        do {
            let sharedBundle = try OpenDeviceEnrollmentBundle(
                url: bundle.url,
                pinStrings: bundle.pins,
                token: bundle.token
            )
            try lanClient.enroll(bundle: sharedBundle)
        } catch let err as OpenDeviceTokenStoreError {
            throw Self.mapTokenStoreError(err)
        } catch let err as LANCertificatePinError {
            throw MetalioTransferError(err.localizedDescription)
        } catch let err as OpenDeviceEnrollmentError {
            throw MetalioTransferError(err.localizedDescription)
        }
    }

    /// Atomically removes both SPKI pins and Keychain Bearer token for the endpoint.
    func forget(url: String) {
        lanClient.forget(url: url)
    }

    func forget(host: String, port: Int) {
        lanClient.forget(host: host, port: port)
    }

    func storedToken(forURL url: String) -> String? {
        lanClient.storedToken(forURL: url)
    }

    func enrolledEntry(forURL url: String) -> LANCertificatePinEntry? {
        lanClient.enrolledEntry(forURL: url)
    }

    func enrolledEntry(forHost host: String) -> LANCertificatePinEntry? {
        lanClient.enrolledEntry(forHost: host)
    }

    func hasEnrolledCredentials(forURL url: String) -> Bool {
        enrolledEntry(forURL: url) != nil && storedToken(forURL: url) != nil
    }

    // MARK: - Direct LAN Pairing (`pdsh-lan-pair-v1`, open-device.md §2.3.1)

    /// Starts a 2-step on-device tap pairing session with `POST /pair/request`.
    ///
    /// Probes the leaf TLS certificate (exact SAN `dNSName == host`, validity window, serverAuth
    /// EKU), keeps `candidatePin` in memory only, and sends a fresh 128-bit CSPRNG `pairSecret`.
    func requestLanPairing(host: String, port: Int, clientName: String) async throws -> MetalioLanPairingSession {
        try Task.checkCancellation()
        let normalizedPort = port <= 0 ? 443 : port
        guard (1...65535).contains(normalizedPort),
              let canonicalHost = MetalioAppBinding.canonicalLANHostname(host) else {
            throw MetalioTransferError("无效的局域网设备地址：\(host)")
        }
        guard let pairSecret = OpenDeviceLanPairRequest.generatePairSecret() else {
            throw MetalioTransferError("无法生成安全配对随机数")
        }
        let safeClientName = Self.sanitizePairingClientName(clientName)
        let body: Data
        do {
            body = try OpenDeviceLanPairRequest(clientName: safeClientName, pairSecret: pairSecret).encoded
        } catch {
            throw MetalioTransferError("无法构造配对请求：\(error.localizedDescription)")
        }
        guard let url = Self.makePairingURL(host: canonicalHost, port: normalizedPort, path: Self.pairRequestPath) else {
            throw MetalioTransferError("无法构造配对请求地址：\(canonicalHost)")
        }

        var request = URLRequest(url: url)
        request.httpMethod = "POST"
        request.setValue(Self.hostHeader(host: canonicalHost, port: normalizedPort), forHTTPHeaderField: "Host")
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        request.httpBody = body

        let delegate = MetalioPairingProbeSessionDelegate(expectedHost: canonicalHost, expectedPort: normalizedPort)
        let cfg = OpenDeviceStrictPinnedDelegate.makeSessionConfiguration(requestTimeout: 10, resourceTimeout: 15)
        let urlSession = URLSession(configuration: cfg, delegate: delegate, delegateQueue: nil)
        defer { urlSession.invalidateAndCancel() }

        let (statusCode, data) = try await Self.performBoundedPairingRequest(
            session: urlSession,
            request: request,
            delegate: delegate,
            diagnosticProvider: { delegate.lastDiagnostic },
            host: canonicalHost,
            context: "发起局域网配对"
        )

        if (300...399).contains(statusCode) {
            throw MetalioTransferError("配对被安全中止：设备返回了不允许的 HTTP 重定向（HTTP \(statusCode)）")
        }
        if statusCode == 409 {
            throw MetalioTransferError("设备当前有另一台手机正在配对，请稍候重试", kind: .busy)
        }
        if statusCode == 404 || statusCode == 405 {
            throw MetalioTransferError("当前设备固件暂不支持免扫码局域网配对，请升级固件或使用下方「扫码绑定（备用）」")
        }
        guard (200...299).contains(statusCode) else {
            let detail = Self.extractSafeErrorDetail(from: data)
            if detail.isEmpty {
                throw MetalioTransferError("发起局域网配对失败（HTTP \(statusCode)）")
            }
            throw MetalioTransferError("发起局域网配对失败（HTTP \(statusCode)）：\(detail)")
        }

        guard let candidatePin = delegate.candidatePin,
              LANCertificatePin(candidatePin) != nil else {
            throw MetalioTransferError("未能提取有效的设备 TLS 公钥指纹，配对已安全中止", kind: .tlsPinMismatch)
        }

        let response: OpenDeviceLanPairResponse
        do {
            response = try OpenDeviceLanPairResponse.parse(String(decoding: data, as: UTF8.self))
        } catch {
            throw MetalioTransferError("设备返回了无法解析的配对响应")
        }
        let expiresIn: Int
        switch response {
        case .pending(let rawExpires):
            expiresIn = max(10, min(rawExpires ?? 60, 300))
        case .error(let code, let message):
            let detail = message ?? code
            throw MetalioTransferError(detail.isEmpty ? "设备拒绝了配对请求" : detail)
        default:
            throw MetalioTransferError("设备返回了意外的配对状态（应为 pending）")
        }

        return MetalioLanPairingSession(
            host: canonicalHost,
            port: normalizedPort,
            candidatePin: candidatePin,
            pairSecret: pairSecret,
            expiresIn: expiresIn
        )
    }

    /// Polls `POST /pair/poll` with the same `pairSecret` over a TLS connection pinned exclusively
    /// to `session.candidatePin`. On `approved`, requires the enrollment pins to contain that
    /// `candidatePin` and the URL endpoint to equal the polled `(host, port)`.
    func pollLanPairing(_ session: MetalioLanPairingSession) async throws -> MetalioLanPairingPollOutcome {
        try Task.checkCancellation()
        guard (1...65535).contains(session.port),
              MetalioAppBinding.canonicalLANHostname(session.host) == session.host,
              LANCertificatePin(session.candidatePin) != nil,
              OpenDeviceLanPairRequest.isValidPairSecret(session.pairSecret),
              let url = Self.makePairingURL(host: session.host, port: session.port, path: Self.pairPollPath) else {
            throw MetalioTransferError("无效的配对会话参数")
        }

        let body: Data
        do {
            body = try OpenDeviceLanPairPoll(pairSecret: session.pairSecret).encoded
        } catch {
            throw MetalioTransferError("无效的配对会话参数")
        }

        var request = URLRequest(url: url)
        request.httpMethod = "POST"
        request.setValue(Self.hostHeader(host: session.host, port: session.port), forHTTPHeaderField: "Host")
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        request.httpBody = body

        let delegate = MetalioPairingSinglePinSessionDelegate(
            expectedHost: session.host,
            expectedPort: session.port,
            expectedPin: session.candidatePin
        )
        let cfg = OpenDeviceStrictPinnedDelegate.makeSessionConfiguration(requestTimeout: 8, resourceTimeout: 12)
        let urlSession = URLSession(configuration: cfg, delegate: delegate, delegateQueue: nil)
        defer { urlSession.invalidateAndCancel() }

        let (statusCode, data) = try await Self.performBoundedPairingRequest(
            session: urlSession,
            request: request,
            delegate: delegate,
            diagnosticProvider: { delegate.lastDiagnostic },
            host: session.host,
            context: "查询配对状态"
        )

        if (300...399).contains(statusCode) {
            throw MetalioTransferError("配对轮询被安全中止：设备返回了不允许的 HTTP 重定向（HTTP \(statusCode)）")
        }
        if statusCode == 404 || statusCode == 410 {
            return .expired
        }
        guard (200...299).contains(statusCode) else {
            let detail = Self.extractSafeErrorDetail(from: data)
            if detail.isEmpty {
                throw MetalioTransferError("查询配对状态失败（HTTP \(statusCode)）")
            }
            throw MetalioTransferError("查询配对状态失败（HTTP \(statusCode)）：\(detail)")
        }

        let response: OpenDeviceLanPairResponse
        do {
            response = try OpenDeviceLanPairResponse.parse(String(decoding: data, as: UTF8.self))
        } catch {
            throw MetalioTransferError("设备返回了无法解析的配对状态响应")
        }

        switch response {
        case .pending:
            return .pending
        case .denied:
            return .denied
        case .expired:
            return .expired
        case .error(let code, _):
            return code == "pair_not_found" ? .expired : .pending
        case .approved(let enrollment):
            guard enrollment.host == session.host,
                  enrollment.port == session.port,
                  enrollment.pinStrings.contains(session.candidatePin) else {
                throw MetalioTransferError(
                    "配对安全校验失败：设备返回的证书指纹或地址与本次配对端点不一致，已安全中止",
                    kind: .tlsPinMismatch
                )
            }
            return .approved(MetalioEnrollmentBundle(
                version: enrollment.version,
                url: enrollment.url,
                host: enrollment.host,
                port: enrollment.port,
                pins: enrollment.pinStrings,
                token: enrollment.token
            ))
        }
    }

    private static func makePairingURL(host: String, port: Int, path: String) -> URL? {
        var components = URLComponents()
        components.scheme = "https"
        components.host = host
        if port != 443 {
            components.port = port
        }
        components.path = path
        return components.url
    }

    private static func hostHeader(host: String, port: Int) -> String {
        port == 443 ? host : "\(host):\(port)"
    }

    private static func sanitizePairingClientName(_ raw: String) -> String {
        let filteredScalars = raw.unicodeScalars.filter { scalar in
            scalar.value >= 0x20 && scalar.value != 0x7F
        }
        let cleaned = String(String.UnicodeScalarView(filteredScalars))
            .trimmingCharacters(in: .whitespacesAndNewlines)
        guard !cleaned.isEmpty else { return "PhoneDSH" }
        var out = ""
        for ch in cleaned {
            let candidate = out + String(ch)
            if candidate.utf8.count > 32 || candidate.count > 32 {
                break
            }
            out = candidate
        }
        return out.isEmpty ? "PhoneDSH" : out
    }

    private static func performBoundedPairingRequest(
        session: URLSession,
        request: URLRequest,
        delegate: URLSessionTaskDelegate,
        diagnosticProvider: () -> LANCertificatePinDiagnostic?,
        host: String,
        context: String
    ) async throws -> (Int, Data) {
        try Task.checkCancellation()
        do {
            let (bytes, response) = try await session.bytes(for: request, delegate: delegate)
            guard let http = response as? HTTPURLResponse else {
                throw MetalioTransferError("\(context)失败：未收到有效的 HTTP 响应")
            }
            if http.expectedContentLength > Int64(maxPairResponseBytes) {
                throw MetalioTransferError("\(context)失败：设备返回数据过大")
            }
            var data = Data()
            if http.expectedContentLength > 0 {
                data.reserveCapacity(min(Int(http.expectedContentLength), maxPairResponseBytes))
            }
            for try await byte in bytes {
                if data.count >= maxPairResponseBytes {
                    throw MetalioTransferError("\(context)失败：设备返回数据超出上限")
                }
                data.append(byte)
            }
            return (http.statusCode, data)
        } catch let err as MetalioTransferError {
            throw err
        } catch {
            if let diag = diagnosticProvider() {
                throw MetalioTransferError(
                    "TLS 证书安全校验失败（\(diag.rawValue)），配对已安全中止",
                    kind: .tlsPinMismatch
                )
            }
            if error is CancellationError || (Task.isCancelled && (error as? URLError)?.code == .cancelled) {
                throw CancellationError()
            }
            throw MetalioTransferError("无法通过 HTTPS 连接 Metalio（\(host)）：\(error.localizedDescription)")
        }
    }

    private static func extractSafeErrorDetail(from data: Data) -> String {
        guard let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            return ""
        }
        return extractSafeErrorDetail(from: obj)
    }

    private static func extractSafeErrorDetail(from obj: [String: Any]) -> String {
        let code = (obj["code"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let message = (obj["message"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)
            ?? (obj["error"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)
            ?? ""
        let parts = [code, message].filter { !$0.isEmpty }
        let combined = parts.joined(separator: ": ")
        // Keep diagnostics short and never echo arbitrary large payloads.
        return combined.count > 160 ? String(combined.prefix(160)) : combined
    }

    // MARK: - Snapshot & Device Meta

    /// Connects over pinned LAN HTTPS `/mcp` (`initialize` -> `device.meta`, `metalio.storage`,
    /// `metalio.list_apps`) and returns the snapshot plus optional `device.meta`.
    func fetchProbe(url: URL, token: String) async throws -> MetalioOpenDeviceProbeResult {
        do {
            return try await lanClient.withMCPSession(url: url, token: token, timeout: 15, resourceTimeout: 30) { session in
                let meta = try await session.fetchDeviceMeta()

                let storageObj = try await session.callTool(name: "metalio.storage", arguments: [:])
                let mounted = (storageObj["mounted"] as? Bool)
                    ?? (storageObj["sdMounted"] as? Bool)
                    ?? false
                guard mounted else {
                    throw MetalioTransferError("Metalio 未挂载 microSD 卡，请先插卡并退出 U 盘模式")
                }
                let total = (storageObj["total"] as? NSNumber)?.uint64Value
                    ?? (storageObj["totalBytes"] as? NSNumber)?.uint64Value
                    ?? 0
                let free = (storageObj["free"] as? NSNumber)?.uint64Value
                    ?? (storageObj["freeBytes"] as? NSNumber)?.uint64Value
                    ?? 0

                let listObj = try await session.callTool(name: "metalio.list_apps", arguments: [:])
                let apps = Self.parseInstalledApps(listObj)
                let snap = MetalioDeviceSnapshot(
                    host: session.endpoint.host,
                    sdMounted: true,
                    totalBytes: total,
                    freeBytes: free,
                    apps: apps,
                    transport: .openDevice
                )
                let skills = await Self.fetchDeviceSkills(session)
                return MetalioOpenDeviceProbeResult(snapshot: snap, meta: meta, skills: skills)
            }
        } catch let err as MetalioTransferError {
            throw err
        } catch let err as OpenDeviceLANError {
            throw Self.mapLANError(err, context: "MCP 请求")
        }
    }

    /// `device-skills.md` §5: only when `tools/list` lists `device.skills`; any failure
    /// yields no device skills and never fails the connection.
    private static func fetchDeviceSkills(_ session: OpenDeviceMCPSession) async -> [DeviceSkill] {
        guard let tools = try? await session.listTools(),
              tools.contains(where: { ($0["name"] as? String) == DeviceSkills.deviceToolName }),
              let result = try? await session.callTool(name: DeviceSkills.deviceToolName, arguments: [:])
        else { return [] }
        return DeviceSkills.parseDeviceResponse(result, kind: "metalio-eink4")
    }

    func fetchSnapshot(url: URL, token: String) async throws -> MetalioDeviceSnapshot {
        try await fetchProbe(url: url, token: token).snapshot
    }

    // MARK: - App Install (Binary Streaming + MCP Fallback)

    /// Installs a compiled ELF app over pinned LAN HTTPS.
    /// Prefers `POST /metalio/apps/upload` (binary `application/octet-stream`), and falls back
    /// to `POST /mcp` `tools/call` `metalio.install_app` ONLY when the upload endpoint returns HTTP 404 or 405.
    func installApp(
        url: URL,
        token: String,
        elfData: Data,
        elfSha256: String,
        iconXzic: Data,
        request: MetalioInstallRequest
    ) async throws {
        guard !elfData.isEmpty else {
            throw MetalioTransferError("ELF 编译产物为空，无法安装")
        }
        var headers: [String: String] = [
            "X-PDSH-SHA256": elfSha256,
            "X-PDSH-App-Id": request.appId,
            "X-PDSH-App-Name": OpenDeviceLANClient.rfc3986Encode(request.name),
            "X-PDSH-App-Version": request.version,
        ]
        if !request.nameEn.isEmpty {
            headers["X-PDSH-App-Name-En"] = OpenDeviceLANClient.rfc3986Encode(request.nameEn)
        }
        if !request.description.isEmpty {
            headers["X-PDSH-App-Desc"] = OpenDeviceLANClient.rfc3986Encode(request.description)
        }
        if iconXzic.count == 2064 {
            let iconB64 = iconXzic.base64EncodedString()
            if iconB64.count == 2752 {
                headers["X-PDSH-Icon-Base64"] = iconB64
            }
        }

        do {
            let (statusCode, data) = try await lanClient.postBinary(
                mcpURL: url,
                path: Self.uploadPath,
                token: token,
                headers: headers,
                body: elfData,
                timeout: 30,
                resourceTimeout: 120
            )

            if statusCode == 404 || statusCode == 405 {
                try await installAppViaMCP(
                    url: url,
                    token: token,
                    elfData: elfData,
                    elfSha256: elfSha256,
                    iconXzic: iconXzic,
                    request: request
                )
                return
            }

            if (200...299).contains(statusCode) {
                if let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
                   let ok = obj["ok"] as? Bool, !ok {
                    let msg = (obj["message"] as? String) ?? (obj["error"] as? String) ?? "设备拒绝安装应用"
                    throw MetalioTransferError(OpenDeviceLANClient.scrubToken(msg, token: token))
                }
                return
            }

            let classified = OpenDeviceLANClient.classifyHTTPError(statusCode: statusCode, data: data, token: token)
            throw Self.mapLANError(classified, context: "上传安装应用")
        } catch let err as MetalioTransferError {
            throw err
        } catch let err as OpenDeviceLANError {
            throw Self.mapLANError(err, context: "上传安装应用")
        }
    }

    private func installAppViaMCP(
        url: URL,
        token: String,
        elfData: Data,
        elfSha256: String,
        iconXzic: Data,
        request: MetalioInstallRequest
    ) async throws {
        var args: [String: Any] = [
            "appId": request.appId,
            "name": request.name,
            "version": request.version,
            "sha256": elfSha256,
            "elfBase64": elfData.base64EncodedString(),
        ]
        if !request.nameEn.isEmpty {
            args["nameEn"] = request.nameEn
        }
        if !request.description.isEmpty {
            args["description"] = request.description
        }
        if iconXzic.count == 2064 {
            let iconB64 = iconXzic.base64EncodedString()
            if iconB64.count == 2752 {
                args["iconBase64"] = iconB64
            }
        }
        let result = try await lanClient.callTool(
            url: url,
            token: token,
            name: "metalio.install_app",
            arguments: args,
            timeout: 30,
            resourceTimeout: 120
        )
        if let ok = result["ok"] as? Bool, !ok {
            let msg = (result["message"] as? String) ?? (result["error"] as? String) ?? "MCP 安装应用失败"
            throw MetalioTransferError(OpenDeviceLANClient.scrubToken(msg, token: token))
        }
    }

    // MARK: - App Remove

    /// Removes an installed app via `POST /mcp` `tools/call` `metalio.remove_app`.
    func removeApp(url: URL, token: String, name: String) async throws -> Int {
        do {
            let obj = try await lanClient.callTool(
                url: url,
                token: token,
                name: "metalio.remove_app",
                arguments: ["name": name],
                timeout: 15,
                resourceTimeout: 30
            )
            if let ok = obj["ok"] as? Bool, !ok {
                let msg = (obj["message"] as? String) ?? (obj["error"] as? String) ?? "删除应用失败"
                throw MetalioTransferError(OpenDeviceLANClient.scrubToken(msg, token: token))
            }
            if let deleted = (obj["deleted"] as? NSNumber)?.intValue {
                return deleted
            }
            if let deletedCount = (obj["deletedCount"] as? NSNumber)?.intValue {
                return deletedCount
            }
            return 1
        } catch let err as MetalioTransferError {
            throw err
        } catch let err as OpenDeviceLANError {
            throw Self.mapLANError(err, context: "删除应用")
        }
    }

    // MARK: - Domain Parsing & Error Localization

    private static func parseInstalledApps(_ obj: [String: Any]) -> [MetalioInstalledApp] {
        let rawList = (obj["apps"] as? [[String: Any]])
            ?? (obj["items"] as? [[String: Any]])
            ?? []
        return rawList.compactMap { entry in
            guard let name = entry["name"] as? String, !name.isEmpty else { return nil }
            let isDir = (entry["dir"] as? Bool) ?? (entry["isDirectory"] as? Bool) ?? true
            let size = (entry["size"] as? NSNumber)?.uint64Value
                ?? (entry["sizeBytes"] as? NSNumber)?.uint64Value
                ?? 0
            return MetalioInstalledApp(name: name, isDirectory: isDir, sizeBytes: size)
        }
    }

    private static func mapTokenStoreError(_ error: OpenDeviceTokenStoreError) -> MetalioTransferError {
        switch error {
        case .invalidEndpoint:
            return MetalioTransferError("无效的 open-device-v1 HTTPS 端点地址")
        case .invalidToken:
            return MetalioTransferError("设备访问凭证格式无效")
        case .keychainFailure(let status):
            return MetalioTransferError("无法将设备访问凭证保存到 Keychain（OSStatus \(status)）")
        }
    }

    private static func mapLANError(_ error: OpenDeviceLANError, context: String) -> MetalioTransferError {
        switch error {
        case .invalidEndpoint:
            return MetalioTransferError(NativeText("无效的 open-device-v1 HTTPS 端点地址", "Invalid open-device-v1 HTTPS endpoint"))
        case .missingPin:
            return MetalioTransferError(
                NativeText("未找到该设备的 SPKI 证书指纹（tls_pin_mismatch），请先重新配对", "Missing SPKI certificate pin (tls_pin_mismatch). Please pair again."),
                kind: .tlsPinMismatch
            )
        case .missingToken:
            return MetalioTransferError(
                NativeText("未找到该设备的访问凭证，请在连接页重新配对", "Missing device access token. Please pair again."),
                kind: .unauthorized
            )
        case .tlsPinFailure(let diagnostic):
            return MetalioTransferError(
                NativeText(
                    "TLS 证书固定校验失败（\(diagnostic.rawValue)），连接已安全中止；如设备已重置，请先点击「忘记设备」再重新配对",
                    "TLS pin verification failed (\(diagnostic.rawValue)). If the device was reset, tap Forget and pair again."
                ),
                kind: .tlsPinMismatch
            )
        case .redirectDisallowed(let statusCode):
            return MetalioTransferError(NativeText("设备返回了不允许的 HTTP 重定向（HTTP \(statusCode)）", "Disallowed HTTP redirect from device (HTTP \(statusCode))"))
        case .unauthorized:
            return MetalioTransferError(
                NativeText(
                    "\(context)鉴权失败（HTTP 401）：令牌无效或设备已重置，请先点击「忘记设备」再重新配对",
                    "\(context) unauthorized (HTTP 401): token invalid or device reset. Tap Forget and pair again."
                ),
                kind: .unauthorized
            )
        case .forbiddenHost:
            return MetalioTransferError(NativeText("\(context)被设备拒绝（HTTP 403）：Host 校验未通过", "\(context) rejected by device (HTTP 403): Host check failed"))
        case .httpError(let statusCode, let code, let message):
            let detail = [code, message].compactMap { $0 }.filter { !$0.isEmpty }.joined(separator: ": ")
            if detail.isEmpty {
                return MetalioTransferError(NativeText("\(context)失败（HTTP \(statusCode)）", "\(context) failed (HTTP \(statusCode))"))
            }
            return MetalioTransferError(NativeText("\(context)失败（HTTP \(statusCode)）：\(detail)", "\(context) failed (HTTP \(statusCode)): \(detail)"))
        case .invalidResponse:
            return MetalioTransferError(NativeText("设备返回了无法解析或超出上限的 MCP 响应", "Unparseable or oversized MCP response from device"))
        case .mcpRPCError(_, let message), .mcpToolError(_, let message):
            return MetalioTransferError(message)
        case .transportError(let host, let message):
            return MetalioTransferError(NativeText("无法通过 HTTPS 连接 Metalio（\(host)）：\(message)", "Cannot connect to Metalio over HTTPS (\(host)): \(message)"))
        }
    }
}
