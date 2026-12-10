// SPDX-License-Identifier: MIT
import CryptoKit
import Foundation
import Security
import XCTest
@testable import PhoneDSHLAN

final class LANCertificatePinStoreTests: XCTestCase {
    private var suiteName: String!
    private var defaults: UserDefaults!
    private var store: LANCertificatePinStore!

    override func setUp() {
        super.setUp()
        suiteName = "LANCertificatePinStoreTests." + UUID().uuidString
        defaults = UserDefaults(suiteName: suiteName)!
        defaults.removePersistentDomain(forName: suiteName)
        store = LANCertificatePinStore(defaults: defaults)
    }

    override func tearDown() {
        defaults.removePersistentDomain(forName: suiteName)
        super.tearDown()
    }

    // MARK: - Pin Format & Enrollment

    func testPinFormatStrictValidation() {
        // Choose bytes whose standard Base64 includes both '+' and '/' so URL-safe replacement tests genuinely mutate it.
        let validDigest = Data([0xFB, 0xEF, 0xFF, 0xFE, 0xFC, 0xFF] + (6..<32).map { UInt8($0) })
        let validEncoded = validDigest.base64EncodedString()
        XCTAssertTrue(validEncoded.contains("+"))
        XCTAssertTrue(validEncoded.contains("/"))
        let validPin = "sha256/" + validEncoded
        XCTAssertNotNil(LANCertificatePin(validPin))
        XCTAssertEqual(LANCertificatePin(validPin)?.digest, validDigest)

        // Reject missing prefix, wrong hash algo, wrong length, missing '=', URL-safe chars, whitespace, non-canonical bits.
        let invalidPins = [
            "",
            validEncoded,
            "sha1/" + validEncoded,
            "SHA256/" + validEncoded,
            "sha256/" + String(validEncoded.dropLast()),
            "sha256/" + validEncoded + "=",
            "sha256/" + validEncoded.replacingOccurrences(of: "+", with: "-"),
            "sha256/" + validEncoded.replacingOccurrences(of: "/", with: "_"),
            "sha256/ " + validEncoded,
            "sha256/" + validEncoded + " ",
            // Non-canonical final base64 char (bottom 2 bits non-zero for 32-byte digest)
            "sha256/" + String(repeating: "A", count: 42) + "B=",
        ]
        for raw in invalidPins {
            XCTAssertNil(LANCertificatePin(raw), "Expected invalid pin to be rejected: \(raw)")
        }
    }

    func testEnrollRejectsALabelIPNonHttpsNonMcpAndBadPinSets() throws {
        let pin1 = try XCTUnwrap(LANCertificatePin(spkiDER: Data("key-1".utf8)))
        let pin2 = try XCTUnwrap(LANCertificatePin(spkiDER: Data("key-2".utf8)))
        let pin3 = try XCTUnwrap(LANCertificatePin(spkiDER: Data("key-3".utf8)))

        let invalidURLs = [
            "https://xn--bcher-kva.local/mcp",
            "https://XN--BCHER-KVA.local/mcp",
            "https://sub.xn--80akhbyknj4f.local/mcp",
            "https://192.168.1.20/mcp",
            "https://[::1]/mcp",
            "http://lamp.local/mcp",
            "https://lamp.local/other",
            "https://lamp.local/mcp?foo=bar",
            "https://LAMP.local/mcp",
            "https://lamp.local./mcp",
        ]
        for url in invalidURLs {
            XCTAssertThrowsError(try store.enroll(url: url, pins: [pin1]), "Should reject \(url)") { error in
                XCTAssertEqual(error as? LANCertificatePinError, .invalidURL, url)
            }
        }

        // Pin set size must be 1 or 2 distinct pins.
        XCTAssertThrowsError(try store.enroll(url: "https://lamp.local/mcp", pins: [])) { error in
            XCTAssertEqual(error as? LANCertificatePinError, .invalidPinSet)
        }
        XCTAssertThrowsError(try store.enroll(url: "https://lamp.local/mcp", pins: [pin1, pin1])) { error in
            XCTAssertEqual(error as? LANCertificatePinError, .invalidPinSet)
        }
        XCTAssertThrowsError(try store.enroll(url: "https://lamp.local/mcp", pins: [pin1, pin2, pin3])) { error in
            XCTAssertEqual(error as? LANCertificatePinError, .invalidPinSet)
        }

        // Valid 2-pin enrollment and port isolation.
        let enrolled443 = try store.enroll(url: "https://lamp.local/mcp", pins: [pin1, pin2])
        XCTAssertEqual(enrolled443.url, "https://lamp.local/mcp")
        XCTAssertEqual(enrolled443.host, "lamp.local")
        XCTAssertEqual(enrolled443.port, 443)

        let enrolled8443 = try store.enroll(url: "https://lamp.local:8443/mcp", pins: [pin3])
        XCTAssertEqual(enrolled8443.url, "https://lamp.local:8443/mcp")
        XCTAssertEqual(store.pins(forHost: "lamp.local", port: 443), [pin1, pin2])
        XCTAssertEqual(store.pins(forHost: "lamp.local", port: 8443), [pin3])
        XCTAssertEqual(store.allEntries().count, 2)

        XCTAssertTrue(store.forget(url: "https://lamp.local/mcp"))
        XCTAssertNil(store.pins(forHost: "lamp.local", port: 443))
        XCTAssertEqual(store.pins(forHost: "lamp.local", port: 8443), [pin3])
    }

    // MARK: - Pin Evaluation & X.509 DER Security Checks

    func testPinnedLeafMatchAndTwoPinRotation() throws {
        let now = Date(timeIntervalSince1970: 1_800_000_000) // 2027-01-15 UTC
        let cert1 = TestX509Builder.makeCertificate(
            spkiSeed: 1,
            dnsNames: ["LAMP.local"], // ASCII case-insensitive match
            notBefore: now.addingTimeInterval(-3600),
            notAfter: now.addingTimeInterval(3600),
            ekuOIDs: [TestX509Builder.oidServerAuth]
        )
        let cert2 = TestX509Builder.makeCertificate(
            spkiSeed: 2,
            dnsNames: ["lamp.local"],
            notBefore: now.addingTimeInterval(-3600),
            notAfter: now.addingTimeInterval(3600),
            ekuOIDs: [TestX509Builder.oidServerAuth, TestX509Builder.oidClientAuth]
        )
        let cert3 = TestX509Builder.makeCertificate(
            spkiSeed: 3,
            dnsNames: ["lamp.local"],
            notBefore: now.addingTimeInterval(-3600),
            notAfter: now.addingTimeInterval(3600),
            ekuOIDs: [TestX509Builder.oidServerAuth]
        )

        let pin1 = try XCTUnwrap(LANCertificatePinEvaluator.spkiPin(forCertificateDER: cert1))
        let pin2 = try XCTUnwrap(LANCertificatePinEvaluator.spkiPin(forCertificateDER: cert2))
        XCTAssertNotEqual(pin1, pin2)

        try store.enroll(url: "https://lamp.local:8443/mcp", pins: [pin1, pin2], now: now)
        let evaluator = LANCertificatePinEvaluator(store: store, now: { now })

        XCTAssertEqual(evaluator.evaluate(leafCertificateDER: cert1, host: "lamp.local", port: 8443), .acceptPinned(pin: pin1))
        XCTAssertEqual(evaluator.evaluate(leafCertificateDER: cert2, host: "lamp.local", port: 8443), .acceptPinned(pin: pin2))
        // Unenrolled key MUST fail closed even with valid SAN, dates, and EKU.
        XCTAssertEqual(evaluator.evaluate(leafCertificateDER: cert3, host: "lamp.local", port: 8443), .reject(.tlsPinMismatch))
        // Different port is NOT pinned -> must delegate to system trust (never acceptPinned).
        XCTAssertEqual(evaluator.evaluate(leafCertificateDER: cert1, host: "lamp.local", port: 443), .useSystemTrust)
        // After forget, falls back to system trust.
        XCTAssertTrue(store.forget(url: "https://lamp.local:8443/mcp"))
        XCTAssertEqual(evaluator.evaluate(leafCertificateDER: cert1, host: "lamp.local", port: 8443), .useSystemTrust)
    }

    func testRejectsWildcardSANSubjectCNOnlyExpiredAndWrongEKU() throws {
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        let validBase = TestX509Builder.makeCertificate(
            spkiSeed: 10,
            dnsNames: ["lamp.local"],
            notBefore: now.addingTimeInterval(-3600),
            notAfter: now.addingTimeInterval(3600),
            ekuOIDs: nil
        )
        let pin = try XCTUnwrap(LANCertificatePinEvaluator.spkiPin(forCertificateDER: validBase))
        try store.enroll(url: "https://lamp.local/mcp", pins: [pin], now: now)
        let evaluator = LANCertificatePinEvaluator(store: store, now: { now })

        // Absent EKU is permitted per lan-mcp.md ("when an extended key usage extension is present, it permits server authentication").
        XCTAssertEqual(evaluator.evaluate(leafCertificateDER: validBase, host: "lamp.local", port: 443), .acceptPinned(pin: pin))

        // Critical SAN (RFC 5280 requires SAN critical when Subject is empty) MUST be parsed and accepted.
        let criticalSAN = TestX509Builder.makeCertificate(
            spkiSeed: 10,
            dnsNames: ["lamp.local"],
            sanCritical: true,
            notBefore: now.addingTimeInterval(-3600),
            notAfter: now.addingTimeInterval(3600),
            ekuOIDs: [TestX509Builder.oidServerAuth],
            ekuCritical: true,
            includeUniqueIDs: true
        )
        XCTAssertEqual(evaluator.evaluate(leafCertificateDER: criticalSAN, host: "lamp.local", port: 443), .acceptPinned(pin: pin))

        // Wildcard-only SAN MUST be rejected.
        let wildcard = TestX509Builder.makeCertificate(
            spkiSeed: 10,
            dnsNames: ["*.local"],
            notBefore: now.addingTimeInterval(-3600),
            notAfter: now.addingTimeInterval(3600),
            ekuOIDs: [TestX509Builder.oidServerAuth]
        )
        XCTAssertEqual(evaluator.evaluate(leafCertificateDER: wildcard, host: "lamp.local", port: 443), .reject(.tlsNameMismatch))

        // Trailing dot in SAN dNSName MUST be rejected.
        let trailingDotSAN = TestX509Builder.makeCertificate(
            spkiSeed: 10,
            dnsNames: ["lamp.local."],
            notBefore: now.addingTimeInterval(-3600),
            notAfter: now.addingTimeInterval(3600),
            ekuOIDs: [TestX509Builder.oidServerAuth]
        )
        XCTAssertEqual(evaluator.evaluate(leafCertificateDER: trailingDotSAN, host: "lamp.local", port: 443), .reject(.tlsNameMismatch))

        // CN-only certificate with no SAN MUST be rejected.
        let cnOnly = TestX509Builder.makeCertificate(
            spkiSeed: 10,
            subjectCN: "lamp.local",
            dnsNames: nil,
            notBefore: now.addingTimeInterval(-3600),
            notAfter: now.addingTimeInterval(3600),
            ekuOIDs: [TestX509Builder.oidServerAuth]
        )
        XCTAssertEqual(evaluator.evaluate(leafCertificateDER: cnOnly, host: "lamp.local", port: 443), .reject(.tlsNameMismatch))

        // Expired and not-yet-valid certificates MUST be rejected.
        let expired = TestX509Builder.makeCertificate(
            spkiSeed: 10,
            dnsNames: ["lamp.local"],
            notBefore: now.addingTimeInterval(-7200),
            notAfter: now.addingTimeInterval(-10),
            ekuOIDs: [TestX509Builder.oidServerAuth]
        )
        XCTAssertEqual(evaluator.evaluate(leafCertificateDER: expired, host: "lamp.local", port: 443), .reject(.tlsCertificateExpired))

        let future = TestX509Builder.makeCertificate(
            spkiSeed: 10,
            dnsNames: ["lamp.local"],
            notBefore: now.addingTimeInterval(60),
            notAfter: now.addingTimeInterval(7200),
            ekuOIDs: [TestX509Builder.oidServerAuth]
        )
        XCTAssertEqual(evaluator.evaluate(leafCertificateDER: future, host: "lamp.local", port: 443), .reject(.tlsCertificateExpired))

        // GeneralizedTime (year >= 2050) must also parse cleanly.
        let genTimeCert = TestX509Builder.makeCertificate(
            spkiSeed: 10,
            dnsNames: ["lamp.local"],
            notBefore: now.addingTimeInterval(-3600),
            notAfter: Date(timeIntervalSince1970: 2_600_000_000), // 2052 UTC
            useGeneralizedTimeForNotAfter: true,
            ekuOIDs: [TestX509Builder.oidServerAuth]
        )
        XCTAssertEqual(evaluator.evaluate(leafCertificateDER: genTimeCert, host: "lamp.local", port: 443), .acceptPinned(pin: pin))

        // EKU present without serverAuth (clientAuth only) MUST be rejected.
        let clientOnlyEKU = TestX509Builder.makeCertificate(
            spkiSeed: 10,
            dnsNames: ["lamp.local"],
            notBefore: now.addingTimeInterval(-3600),
            notAfter: now.addingTimeInterval(3600),
            ekuOIDs: [TestX509Builder.oidClientAuth]
        )
        XCTAssertEqual(evaluator.evaluate(leafCertificateDER: clientOnlyEKU, host: "lamp.local", port: 443), .reject(.tlsEKUInvalid))

        // A-label host MUST be rejected immediately as tlsHostnameInvalid.
        XCTAssertEqual(evaluator.evaluate(leafCertificateDER: validBase, host: "xn--bcher-kva.local", port: 443), .reject(.tlsHostnameInvalid))
        XCTAssertEqual(evaluator.evaluate(leafCertificateDER: validBase, host: "LAMP.local", port: 443), .reject(.tlsHostnameInvalid))
    }

    func testRejectsMalformedDERAndTrailingBytes() throws {
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        let valid = TestX509Builder.makeCertificate(
            spkiSeed: 20,
            dnsNames: ["lamp.local"],
            notBefore: now.addingTimeInterval(-3600),
            notAfter: now.addingTimeInterval(3600),
            ekuOIDs: [TestX509Builder.oidServerAuth]
        )
        let pin = try XCTUnwrap(LANCertificatePinEvaluator.spkiPin(forCertificateDER: valid))
        try store.enroll(url: "https://lamp.local/mcp", pins: [pin], now: now)
        let evaluator = LANCertificatePinEvaluator(store: store, now: { now })

        // Nil/empty chain.
        XCTAssertEqual(evaluator.evaluate(leafCertificateDER: nil, host: "lamp.local"), .reject(.tlsChainMissing))
        XCTAssertEqual(evaluator.evaluate(leafCertificateDER: Data(), host: "lamp.local"), .reject(.tlsChainMissing))
        // Trailing garbage after certificate SEQUENCE.
        XCTAssertEqual(evaluator.evaluate(leafCertificateDER: valid + Data([0x00]), host: "lamp.local"), .reject(.tlsChainMissing))
        // Indefinite length (0x30 0x80 0x00 0x00).
        XCTAssertEqual(evaluator.evaluate(leafCertificateDER: Data([0x30, 0x80, 0x00, 0x00]), host: "lamp.local"), .reject(.tlsChainMissing))
        // Non-minimal length (0x30 0x81 0x05 ...).
        XCTAssertEqual(evaluator.evaluate(leafCertificateDER: Data([0x30, 0x81, 0x01, 0x00]), host: "lamp.local"), .reject(.tlsChainMissing))
        // Duplicate SAN extensions.
        let dupSAN = TestX509Builder.makeCertificate(
            spkiSeed: 20,
            dnsNames: ["lamp.local"],
            duplicateSAN: true,
            notBefore: now.addingTimeInterval(-3600),
            notAfter: now.addingTimeInterval(3600),
            ekuOIDs: [TestX509Builder.oidServerAuth]
        )
        XCTAssertEqual(evaluator.evaluate(leafCertificateDER: dupSAN, host: "lamp.local"), .reject(.tlsChainMissing))
    }

    func testSecTrustIntegrationAndSessionDelegateHardening() throws {
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        let certDER = TestX509Builder.makeCertificate(
            spkiSeed: 30,
            dnsNames: ["sensor.local"],
            notBefore: now.addingTimeInterval(-3600),
            notAfter: now.addingTimeInterval(3600),
            ekuOIDs: [TestX509Builder.oidServerAuth]
        )
        let secCert = try XCTUnwrap(SecCertificateCreateWithData(nil, certDER as CFData))
        var trust: SecTrust?
        let policy = SecPolicyCreateSSL(true, "sensor.local" as CFString)
        XCTAssertEqual(SecTrustCreateWithCertificates([secCert] as CFArray, policy, &trust), errSecSuccess)
        let serverTrust = try XCTUnwrap(trust)

        let pin = try XCTUnwrap(LANCertificatePinEvaluator.spkiPin(forCertificateDER: certDER))
        try store.enroll(url: "https://sensor.local/mcp", pins: [pin], now: now)
        let evaluator = LANCertificatePinEvaluator(store: store, now: { now })
        XCTAssertEqual(evaluator.evaluate(serverTrust: serverTrust, host: "sensor.local", port: 443), .acceptPinned(pin: pin))

        // Session configuration enforces TLS 1.2+ and disables cookies/cache/credential storage.
        let config = LANCertificatePinSessionDelegate.makeSessionConfiguration()
        XCTAssertEqual(config.tlsMinimumSupportedProtocolVersion, .TLSv12)
        XCTAssertFalse(config.httpShouldSetCookies)
        XCTAssertNil(config.urlCredentialStorage)

        // Redirects MUST be refused so bearer tokens cannot leak across hosts.
        let delegate = LANCertificatePinSessionDelegate(evaluator: evaluator)
        let session = URLSession(configuration: config, delegate: delegate, delegateQueue: nil)
        defer { session.invalidateAndCancel() }
        let task = session.dataTask(with: URL(string: "https://sensor.local/mcp")!)
        let redirect = HTTPURLResponse(
            url: URL(string: "https://sensor.local/mcp")!,
            statusCode: 302,
            httpVersion: "HTTP/1.1",
            headerFields: ["Location": "https://attacker.example/steal"]
        )!
        let redirectedRequest = URLRequest(url: URL(string: "https://attacker.example/steal")!)
        let expectation = expectation(description: "redirect refused")
        delegate.urlSession(session, task: task, willPerformHTTPRedirection: redirect, newRequest: redirectedRequest) { next in
            XCTAssertNil(next, "LAN MCP delegate must never follow HTTP redirects")
            expectation.fulfill()
        }
        wait(for: [expectation], timeout: 2.0)
    }
}

// MARK: - Deterministic Pure-Swift X.509 DER Certificate Builder for Tests

private enum TestX509Builder {
    static let oidServerAuth: [UInt8] = [0x2B, 0x06, 0x01, 0x05, 0x05, 0x07, 0x03, 0x01]
    static let oidClientAuth: [UInt8] = [0x2B, 0x06, 0x01, 0x05, 0x05, 0x07, 0x03, 0x02]
    private static let oidSAN: [UInt8] = [0x55, 0x1D, 0x11]
    private static let oidEKU: [UInt8] = [0x55, 0x1D, 0x25]
    private static let oidCN: [UInt8] = [0x55, 0x04, 0x03]
    private static let oidECDSAWithSHA256: [UInt8] = [0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x04, 0x03, 0x02]
    private static let oidECPublicKey: [UInt8] = [0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x02, 0x01]
    private static let oidPrime256v1: [UInt8] = [0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x03, 0x01, 0x07]

    static func makeCertificate(
        spkiSeed: UInt8,
        subjectCN: String = "test-device",
        dnsNames: [String]?,
        sanCritical: Bool = false,
        duplicateSAN: Bool = false,
        notBefore: Date,
        notAfter: Date,
        useGeneralizedTimeForNotAfter: Bool = false,
        ekuOIDs: [[UInt8]]?,
        ekuCritical: Bool = false,
        includeUniqueIDs: Bool = false
    ) -> Data {
        // Real P-256 key so SecCertificateCreateWithData accepts the generated DER.
        var seedBytes = [UInt8](repeating: 0, count: 32)
        seedBytes[31] = max(1, spkiSeed)
        let privateKey = try! P256.Signing.PrivateKey(rawRepresentation: Data(seedBytes))
        let pubX963 = Array(privateKey.publicKey.x963Representation)

        let version = tlv(0xA0, derInteger([0x02])) // v3
        let serial = derInteger([0x01, spkiSeed])
        let sigAlg = sequence(oid(oidECDSAWithSHA256))
        let name = sequence(set(sequence(oid(oidCN) + tlv(0x0C, Array(subjectCN.utf8)))))
        let validity = sequence(
            asn1Time(notBefore, generalized: false) +
            asn1Time(notAfter, generalized: useGeneralizedTimeForNotAfter)
        )
        let spki = sequence(
            sequence(oid(oidECPublicKey) + oid(oidPrime256v1)) +
            bitString(pubX963)
        )

        var tbsBody = version + serial + sigAlg + name + validity + name + spki
        if includeUniqueIDs {
            tbsBody += tlv(0x81, [0x00, 0xAA])
            tbsBody += tlv(0x82, [0x00, 0xBB])
        }

        var extensions: [UInt8] = []
        if let dnsNames {
            var sanBody: [UInt8] = []
            for dns in dnsNames {
                sanBody += tlv(0x82, Array(dns.utf8))
            }
            let sanExt = makeExtension(oidBytes: oidSAN, critical: sanCritical, value: sequence(sanBody))
            extensions += sanExt
            if duplicateSAN {
                extensions += sanExt
            }
        }
        if let ekuOIDs {
            var ekuBody: [UInt8] = []
            for item in ekuOIDs {
                ekuBody += oid(item)
            }
            extensions += makeExtension(oidBytes: oidEKU, critical: ekuCritical, value: sequence(ekuBody))
        }
        if !extensions.isEmpty {
            tbsBody += tlv(0xA3, sequence(extensions))
        }

        let tbs = sequence(tbsBody)
        let signature = try! privateKey.signature(for: Data(tbs)).derRepresentation
        let cert = sequence(tbs + sigAlg + bitString(Array(signature)))
        return Data(cert)
    }

    private static func makeExtension(oidBytes: [UInt8], critical: Bool, value: [UInt8]) -> [UInt8] {
        var body = oid(oidBytes)
        if critical {
            body += tlv(0x01, [0xFF])
        }
        body += tlv(0x04, value)
        return sequence(body)
    }

    private static func asn1Time(_ date: Date, generalized: Bool) -> [UInt8] {
        let formatter = DateFormatter()
        formatter.calendar = Calendar(identifier: .gregorian)
        formatter.timeZone = TimeZone(secondsFromGMT: 0)
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.dateFormat = generalized ? "yyyyMMddHHmmss'Z'" : "yyMMddHHmmss'Z'"
        let text = formatter.string(from: date)
        return tlv(generalized ? 0x18 : 0x17, Array(text.utf8))
    }

    private static func sequence(_ body: [UInt8]) -> [UInt8] { tlv(0x30, body) }
    private static func set(_ body: [UInt8]) -> [UInt8] { tlv(0x31, body) }
    private static func oid(_ bytes: [UInt8]) -> [UInt8] { tlv(0x06, bytes) }
    private static func derInteger(_ bytes: [UInt8]) -> [UInt8] { tlv(0x02, bytes) }
    private static func bitString(_ bytes: [UInt8]) -> [UInt8] { tlv(0x03, [0x00] + bytes) }

    private static func tlv(_ tag: UInt8, _ content: [UInt8]) -> [UInt8] {
        [tag] + derLength(content.count) + content
    }

    private static func derLength(_ length: Int) -> [UInt8] {
        if length < 128 { return [UInt8(length)] }
        var lenBytes: [UInt8] = []
        var value = length
        while value > 0 {
            lenBytes.insert(UInt8(value & 0xFF), at: 0)
            value >>= 8
        }
        return [UInt8(0x80 | lenBytes.count)] + lenBytes
    }
}
