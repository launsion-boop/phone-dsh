// SPDX-License-Identifier: MIT
import CryptoKit
import Foundation
import Security
import XCTest
@testable import PhoneDSHLAN

final class OpenDeviceLANTests: XCTestCase {
    private var suiteName: String!
    private var defaults: UserDefaults!
    private var pinStore: LANCertificatePinStore!
    private var keychainBackend: MockKeychainBackend!
    private var tokenStore: OpenDeviceTokenStore!

    private let samplePin1 = "sha256/47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU="
    private let samplePin2 = "sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
    private let sampleToken = "aB3dE5fG7hI9jK1lM3nO5pQ7rS9tU1vW3xY5zA7bC9d"

    override func setUp() {
        super.setUp()
        suiteName = "OpenDeviceLANTests." + UUID().uuidString
        defaults = UserDefaults(suiteName: suiteName)!
        defaults.removePersistentDomain(forName: suiteName)
        pinStore = LANCertificatePinStore(defaults: defaults)
        keychainBackend = MockKeychainBackend()
        tokenStore = OpenDeviceTokenStore(backend: keychainBackend)
        MockLANURLProtocol.reset()
    }

    override func tearDown() {
        MockLANURLProtocol.reset()
        defaults.removePersistentDomain(forName: suiteName)
        super.tearDown()
    }

    // MARK: - 1. pdsh-enroll-v1 Valid & Invalid Vectors

    func testEnrollmentBundleValidVectorsAndRedaction() throws {
        // Default port 443 omitted, 1 pin, 32-byte token boundary
        let minToken = String(repeating: "A", count: 32)
        let json443 = """
        {"v":1,"url":"https://pdsh-a1b2c3.example/mcp","pins":["\(samplePin1)"],"token":"\(minToken)"}
        """
        let bundle443 = try OpenDeviceEnrollmentBundle.parse(json443)
        XCTAssertEqual(bundle443.version, 1)
        XCTAssertEqual(bundle443.url, "https://pdsh-a1b2c3.example/mcp")
        XCTAssertEqual(bundle443.host, "pdsh-a1b2c3.example")
        XCTAssertEqual(bundle443.port, 443)
        XCTAssertEqual(bundle443.baseOrigin, "https://pdsh-a1b2c3.example")
        XCTAssertEqual(bundle443.pinStrings, [samplePin1])
        XCTAssertEqual(bundle443.token, minToken)
        XCTAssertFalse(bundle443.description.contains(minToken))
        XCTAssertFalse(bundle443.debugDescription.contains(minToken))
        XCTAssertTrue(bundle443.description.contains("<redacted>"))

        // Explicit non-443 port, 2 distinct pins, 128-byte token boundary (printable ASCII range 0x21..0x7E)
        let maxToken = String(repeating: "Z", count: 120) + "!#$%&*+~"
        XCTAssertEqual(maxToken.utf8.count, 128)
        let json8443 = """
        {"v":1,"url":"https://metalio-01.example:8443/mcp","pins":["\(samplePin1)","\(samplePin2)"],"token":"\(maxToken)"}
        """
        let bundle8443 = try OpenDeviceEnrollmentBundle.parse(json8443)
        XCTAssertEqual(bundle8443.host, "metalio-01.example")
        XCTAssertEqual(bundle8443.port, 8443)
        XCTAssertEqual(bundle8443.baseOrigin, "https://metalio-01.example:8443")
        XCTAssertEqual(bundle8443.pins.count, 2)
        XCTAssertFalse(bundle8443.description.contains(maxToken))
    }

    func testEnrollmentBundleInvalidVectorsAndNoTokenEcho() {
        let validBase = """
        {"v":1,"url":"https://pdsh-a1b2c3.example:8443/mcp","pins":["\(samplePin1)"],"token":"\(sampleToken)"}
        """
        XCTAssertNotNil(OpenDeviceEnrollmentBundle.parseOrNil(validBase))

        // Oversized (> 512 UTF-8 bytes)
        let oversized = validBase + String(repeating: " ", count: 513 - validBase.utf8.count)
        XCTAssertEqual(oversized.utf8.count, 513)
        assertEnrollmentError(oversized, expected: .payloadTooLarge, secretToken: sampleToken)

        // Malformed JSON
        assertEnrollmentError("{not-json", expected: .invalidJSON, secretToken: sampleToken)
        assertEnrollmentError("   ", expected: .invalidJSON, secretToken: sampleToken)

        // Schema violations (closed object, version type/value)
        let schemaCases = [
            "[]",
            "\"hello\"",
            #"{"v":2,"url":"https://pdsh-a1b2c3.example/mcp","pins":["\#(samplePin1)"],"token":"\#(sampleToken)"}"#,
            #"{"v":0,"url":"https://pdsh-a1b2c3.example/mcp","pins":["\#(samplePin1)"],"token":"\#(sampleToken)"}"#,
            #"{"v":true,"url":"https://pdsh-a1b2c3.example/mcp","pins":["\#(samplePin1)"],"token":"\#(sampleToken)"}"#,
            #"{"v":1.5,"url":"https://pdsh-a1b2c3.example/mcp","pins":["\#(samplePin1)"],"token":"\#(sampleToken)"}"#,
            #"{"v":"1","url":"https://pdsh-a1b2c3.example/mcp","pins":["\#(samplePin1)"],"token":"\#(sampleToken)"}"#,
            #"{"v":1,"url":"https://pdsh-a1b2c3.example/mcp","pins":["\#(samplePin1)"],"token":"\#(sampleToken)","extra":1}"#,
            #"{"v":1,"url":"https://pdsh-a1b2c3.example/mcp","pins":["\#(samplePin1)"]}"#,
        ]
        for raw in schemaCases {
            assertEnrollmentError(raw, expected: .invalidSchema, secretToken: sampleToken)
        }

        // URL violations (non-HTTPS, explicit :443, leading zero port, IP literals, A-label, uppercase, root dot, bad path/query)
        let invalidURLs = [
            "http://pdsh-a1b2c3.example/mcp",
            "https://pdsh-a1b2c3.example:443/mcp",
            "https://pdsh-a1b2c3.example:08443/mcp",
            "https://pdsh-a1b2c3.example:0/mcp",
            "https://pdsh-a1b2c3.example:65536/mcp",
            "https://192.168.1.50:8443/mcp",
            "https://" + "[::1]:8443/mcp",
            "https://xn--bcher-kva.example/mcp",
            "https://PDSH-A1B2C3.example/mcp",
            "https://pdsh-a1b2c3.example./mcp",
            "https://pdsh-a1b2c3.example/other",
            "https://pdsh-a1b2c3.example/mcp?foo=1",
            "https://pdsh-a1b2c3.example/mcp#frag",
            "https://user@api.example.com/mcp",
            "https://" + "device." + "0x10/mcp",
            "https://" + "device." + "123/mcp",
        ]
        for url in invalidURLs {
            let raw = #"{"v":1,"url":"\#(url)","pins":["\#(samplePin1)"],"token":"\#(sampleToken)"}"#
            assertEnrollmentError(raw, expected: .invalidURL, secretToken: sampleToken)
        }

        // Pin violations (0 pins, 3 pins, duplicate pins, invalid pin encoding)
        let pinCases: [[String]] = [
            [],
            [samplePin1, samplePin1],
            [samplePin1, samplePin2, "sha256/BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB="],
            ["sha1/47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU="],
            ["sha256/47DEQpj8HBSa-_TImW-5JCeuQeRkm5NMpJWZG3hSuFU="],
            ["sha256/not-valid"],
        ]
        for pins in pinCases {
            let pinsJSON = pins.map { "\"\($0)\"" }.joined(separator: ",")
            let raw = #"{"v":1,"url":"https://pdsh-a1b2c3.example/mcp","pins":[\#(pinsJSON)],"token":"\#(sampleToken)"}"#
            assertEnrollmentError(raw, expected: .invalidPins, secretToken: sampleToken)
        }

        // Token violations (<32, >128, whitespace, control chars, non-ASCII)
        let badTokens = [
            String(repeating: "a", count: 31),
            String(repeating: "a", count: 129),
            String(repeating: "a", count: 16) + " " + String(repeating: "b", count: 16),
            String(repeating: "a", count: 16) + "\\n" + String(repeating: "b", count: 16),
            String(repeating: "a", count: 31) + "é",
        ]
        for badToken in badTokens {
            let raw = #"{"v":1,"url":"https://pdsh-a1b2c3.example/mcp","pins":["\#(samplePin1)"],"token":"\#(badToken)"}"#
            assertEnrollmentError(raw, expected: .invalidToken, secretToken: badToken)
        }
    }

    private func assertEnrollmentError(
        _ raw: String,
        expected: OpenDeviceEnrollmentError,
        secretToken: String,
        file: StaticString = #filePath,
        line: UInt = #line
    ) {
        XCTAssertThrowsError(try OpenDeviceEnrollmentBundle.parse(raw), file: file, line: line) { error in
            XCTAssertEqual(error as? OpenDeviceEnrollmentError, expected, file: file, line: line)
            let desc = error.localizedDescription
            XCTAssertFalse(desc.contains(secretToken), "Error description must never echo token", file: file, line: line)
        }
    }

    // MARK: - 2. Strict Fail-Closed Pinning (No OS-Trust Fallback, No Redirects)

    func testStrictPinnedDelegateFailClosedAndNoRedirects() throws {
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        let cert1 = TestCertFactory.makeCertificate(
            spkiSeed: 41,
            dnsNames: ["metalio-1.example"],
            notBefore: now.addingTimeInterval(-3600),
            notAfter: now.addingTimeInterval(3600),
            ekuOIDs: [TestCertFactory.oidServerAuth]
        )
        let cert2 = TestCertFactory.makeCertificate(
            spkiSeed: 42,
            dnsNames: ["metalio-1.example"],
            notBefore: now.addingTimeInterval(-3600),
            notAfter: now.addingTimeInterval(3600),
            ekuOIDs: [TestCertFactory.oidServerAuth]
        )
        let certOtherHost = TestCertFactory.makeCertificate(
            spkiSeed: 43,
            dnsNames: ["other-device.example"],
            notBefore: now.addingTimeInterval(-3600),
            notAfter: now.addingTimeInterval(3600),
            ekuOIDs: [TestCertFactory.oidServerAuth]
        )
        let pin1 = try XCTUnwrap(LANCertificatePinEvaluator.spkiPin(forCertificateDER: cert1))
        let pin2 = try XCTUnwrap(LANCertificatePinEvaluator.spkiPin(forCertificateDER: cert2))
        let pinOther = try XCTUnwrap(LANCertificatePinEvaluator.spkiPin(forCertificateDER: certOtherHost))

        try pinStore.enroll(url: "https://metalio-1.example:8443/mcp", pins: [pin1], now: now)
        try pinStore.enroll(url: "https://other-device.example:8443/mcp", pins: [pinOther], now: now)

        // Bound to expected endpoint metalio-1.example:8443
        let boundDelegate = OpenDeviceStrictPinnedDelegate(
            expectedEndpoint: LANEndpoint(host: "metalio-1.example", port: 8443),
            pinStore: pinStore,
            now: { now }
        )

        // Enrolled pin accepted
        XCTAssertEqual(
            boundDelegate.evaluateChallenge(
                authenticationMethod: NSURLAuthenticationMethodServerTrust,
                host: "metalio-1.example",
                port: 8443,
                leafCertificateDER: cert1
            ),
            .acceptPinned(pin1)
        )

        // Unenrolled key rejected fail-closed
        XCTAssertEqual(
            boundDelegate.evaluateChallenge(
                authenticationMethod: NSURLAuthenticationMethodServerTrust,
                host: "metalio-1.example",
                port: 8443,
                leafCertificateDER: cert2
            ),
            .cancel(.tlsPinMismatch)
        )

        // Even another enrolled endpoint fails closed with .tlsNameMismatch when bound to expectedEndpoint
        XCTAssertEqual(
            boundDelegate.evaluateChallenge(
                authenticationMethod: NSURLAuthenticationMethodServerTrust,
                host: "other-device.example",
                port: 8443,
                leafCertificateDER: certOtherHost
            ),
            .cancel(.tlsNameMismatch)
        )

        // Wrong port fails closed with .tlsNameMismatch
        XCTAssertEqual(
            boundDelegate.evaluateChallenge(
                authenticationMethod: NSURLAuthenticationMethodServerTrust,
                host: "metalio-1.example",
                port: 443,
                leafCertificateDER: cert1
            ),
            .cancel(.tlsNameMismatch)
        )

        // Non-ServerTrust auth challenge MUST cancel (never .performDefaultHandling)
        XCTAssertEqual(
            boundDelegate.evaluateChallenge(
                authenticationMethod: NSURLAuthenticationMethodHTTPBasic,
                host: "metalio-1.example",
                port: 8443,
                leafCertificateDER: cert1
            ),
            .cancel(nil)
        )

        // Unbound multi-device delegate (e.g. LAN audio stream): still strictly fail-closed!
        // Unenrolled host MUST cancel with .tlsPinMismatch — NEVER fall back to OS trust!
        let multiDelegate = OpenDeviceStrictPinnedDelegate(
            expectedEndpoint: nil,
            pinStore: pinStore,
            now: { now }
        )
        XCTAssertEqual(
            multiDelegate.evaluateChallenge(
                authenticationMethod: NSURLAuthenticationMethodServerTrust,
                host: "metalio-1.example",
                port: 8443,
                leafCertificateDER: cert1
            ),
            .acceptPinned(pin1)
        )
        XCTAssertEqual(
            multiDelegate.evaluateChallenge(
                authenticationMethod: NSURLAuthenticationMethodServerTrust,
                host: "unpinned-public.example",
                port: 443,
                leafCertificateDER: cert1
            ),
            .cancel(.tlsPinMismatch)
        )
        // Missing cert chain fails closed
        XCTAssertEqual(
            multiDelegate.evaluateChallenge(
                authenticationMethod: NSURLAuthenticationMethodServerTrust,
                host: "metalio-1.example",
                port: 8443,
                leafCertificateDER: nil
            ),
            .cancel(.tlsChainMissing)
        )
        // Invalid hostname (A-label / uppercase) fails closed
        XCTAssertEqual(
            multiDelegate.evaluateChallenge(
                authenticationMethod: NSURLAuthenticationMethodServerTrust,
                host: "xn--bcher-kva.example",
                port: 8443,
                leafCertificateDER: cert1
            ),
            .cancel(.tlsHostnameInvalid)
        )

        // Expired / wildcard / wrong EKU certificates fail closed
        let expiredCert = TestCertFactory.makeCertificate(
            spkiSeed: 41,
            dnsNames: ["metalio-1.example"],
            notBefore: now.addingTimeInterval(-7200),
            notAfter: now.addingTimeInterval(-60),
            ekuOIDs: [TestCertFactory.oidServerAuth]
        )
        XCTAssertEqual(
            multiDelegate.evaluateChallenge(
                authenticationMethod: NSURLAuthenticationMethodServerTrust,
                host: "metalio-1.example",
                port: 8443,
                leafCertificateDER: expiredCert
            ),
            .cancel(.tlsCertificateExpired)
        )

        let wildcardCert = TestCertFactory.makeCertificate(
            spkiSeed: 41,
            dnsNames: ["*.example"],
            notBefore: now.addingTimeInterval(-3600),
            notAfter: now.addingTimeInterval(3600),
            ekuOIDs: [TestCertFactory.oidServerAuth]
        )
        XCTAssertEqual(
            multiDelegate.evaluateChallenge(
                authenticationMethod: NSURLAuthenticationMethodServerTrust,
                host: "metalio-1.example",
                port: 8443,
                leafCertificateDER: wildcardCert
            ),
            .cancel(.tlsNameMismatch)
        )

        let wrongEKUCert = TestCertFactory.makeCertificate(
            spkiSeed: 41,
            dnsNames: ["metalio-1.example"],
            notBefore: now.addingTimeInterval(-3600),
            notAfter: now.addingTimeInterval(3600),
            ekuOIDs: [TestCertFactory.oidClientAuth]
        )
        XCTAssertEqual(
            multiDelegate.evaluateChallenge(
                authenticationMethod: NSURLAuthenticationMethodServerTrust,
                host: "metalio-1.example",
                port: 8443,
                leafCertificateDER: wrongEKUCert
            ),
            .cancel(.tlsEKUInvalid)
        )

        // Session configuration hardening
        let cfg = OpenDeviceStrictPinnedDelegate.makeSessionConfiguration(requestTimeout: 12, resourceTimeout: 45)
        XCTAssertEqual(cfg.tlsMinimumSupportedProtocolVersion, .TLSv12)
        XCTAssertFalse(cfg.httpShouldSetCookies)
        XCTAssertNil(cfg.urlCredentialStorage)
        XCTAssertFalse(cfg.waitsForConnectivity)
        XCTAssertEqual(cfg.timeoutIntervalForRequest, 12)
        XCTAssertEqual(cfg.timeoutIntervalForResource, 45)

        // Redirects MUST be refused
        let session = URLSession(configuration: cfg, delegate: boundDelegate, delegateQueue: nil)
        defer { session.invalidateAndCancel() }
        let task = session.dataTask(with: URL(string: "https://metalio-1.example:8443/mcp")!)
        let redirect = HTTPURLResponse(
            url: URL(string: "https://metalio-1.example:8443/mcp")!,
            statusCode: 307,
            httpVersion: "HTTP/1.1",
            headerFields: ["Location": "https://attacker.example/steal"]
        )!
        let nextReq = URLRequest(url: URL(string: "https://attacker.example/steal")!)
        let exp = expectation(description: "redirect refused")
        boundDelegate.urlSession(session, task: task, willPerformHTTPRedirection: redirect, newRequest: nextReq) { result in
            XCTAssertNil(result)
            exp.fulfill()
        }
        wait(for: [exp], timeout: 2.0)

        // Two-pin rotation works when both pins enrolled
        try pinStore.enroll(url: "https://metalio-1.example:8443/mcp", pins: [pin1, pin2], now: now)
        XCTAssertEqual(
            boundDelegate.evaluateChallenge(
                authenticationMethod: NSURLAuthenticationMethodServerTrust,
                host: "metalio-1.example",
                port: 8443,
                leafCertificateDER: cert2
            ),
            .acceptPinned(pin2)
        )

        // Task-level challenge selector MUST be implemented for `URLSession.bytes(for:)` / `bytes(for:delegate:)`
        // (Apple's AsyncBytes proxy only invokes task-level `URLSessionTaskDelegate` auth challenges).
        let taskChallengeSel = #selector(URLSessionTaskDelegate.urlSession(_:task:didReceive:completionHandler:))
        XCTAssertTrue(
            boundDelegate.responds(to: taskChallengeSel),
            "OpenDeviceStrictPinnedDelegate must implement task-level didReceive challenge for URLSession.bytes(for:)"
        )
        let pinSessionDelegate = LANCertificatePinSessionDelegate(
            evaluator: LANCertificatePinEvaluator(store: pinStore, now: { now })
        )
        XCTAssertTrue(
            pinSessionDelegate.responds(to: taskChallengeSel),
            "LANCertificatePinSessionDelegate must implement task-level didReceive challenge for URLSession.bytes(for:)"
        )

        // Exercise task-level didReceive challenge directly with a non-ServerTrust challenge -> must cancel fail-closed
        let basicSpace = URLProtectionSpace(
            host: "metalio-1.example",
            port: 8443,
            protocol: "https",
            realm: nil,
            authenticationMethod: NSURLAuthenticationMethodHTTPBasic
        )
        let dummyChallenge = URLAuthenticationChallenge(
            protectionSpace: basicSpace,
            proposedCredential: nil,
            previousFailureCount: 0,
            failureResponse: nil,
            error: nil,
            sender: DummyAuthChallengeSender()
        )
        let taskChallengeExp = expectation(description: "task-level challenge cancels fail-closed")
        boundDelegate.urlSession(session, task: task, didReceive: dummyChallenge) { disposition, credential in
            XCTAssertEqual(disposition, .cancelAuthenticationChallenge)
            XCTAssertNil(credential)
            taskChallengeExp.fulfill()
        }
        wait(for: [taskChallengeExp], timeout: 2.0)
    }

    // MARK: - 3. Token Store Normalization, Keychain Security & Legacy Migration

    func testTokenStoreNormalizationAccessibilityAndLegacyMigration() throws {
        // Key normalization
        XCTAssertEqual(OpenDeviceTokenStore.accountKey(host: "metalio-01.example", port: 0), "metalio-01.example:443")
        XCTAssertEqual(OpenDeviceTokenStore.accountKey(host: "metalio-01.example", port: -1), "metalio-01.example:443")
        XCTAssertEqual(OpenDeviceTokenStore.accountKey(host: "METALIO-01.EXAMPLE.", port: 8443), "metalio-01.example:8443")
        XCTAssertEqual(OpenDeviceTokenStore.accountKey(forURL: "https://metalio-01.example/mcp"), "metalio-01.example:443")
        XCTAssertEqual(OpenDeviceTokenStore.accountKey(forURL: "https://metalio-01.example:8443/mcp"), "metalio-01.example:8443")

        // Reject invalid endpoints
        XCTAssertNil(OpenDeviceTokenStore.accountKey(host: "192.168.1.50", port: 8443))
        XCTAssertNil(OpenDeviceTokenStore.accountKey(host: "xn--bcher-kva.example", port: 443))
        XCTAssertNil(OpenDeviceTokenStore.accountKey(host: "metalio-01.example", port: 70000))
        XCTAssertNil(OpenDeviceTokenStore.accountKey(forURL: "http://metalio-01.example/mcp"))

        // Save enforces kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        try tokenStore.save(token: sampleToken, host: "Metalio-01.example.", port: 0)
        XCTAssertEqual(tokenStore.load(host: "metalio-01.example", port: 443), sampleToken)
        XCTAssertEqual(
            keychainBackend.accessibility(service: OpenDeviceTokenStore.defaultService, account: "metalio-01.example:443"),
            kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly as String
        )

        // Rejects empty / whitespace / control-char tokens without echoing them
        XCTAssertThrowsError(try tokenStore.save(token: "", host: "metalio-01.example", port: 443)) { err in
            XCTAssertEqual(err as? OpenDeviceTokenStoreError, .invalidToken)
        }
        XCTAssertThrowsError(try tokenStore.save(token: "bad token\r\n", host: "metalio-01.example", port: 443)) { err in
            XCTAssertEqual(err as? OpenDeviceTokenStoreError, .invalidToken)
            XCTAssertFalse(err.localizedDescription.contains("bad token"))
        }

        // Transparent migration from legacy Metalio Keychain service on read
        let legacyToken = "LegacyToken_123456789012345678901234567890"
        _ = keychainBackend.add(
            service: OpenDeviceTokenStore.legacyMetalioService,
            account: "legacy-box.example:8443",
            data: Data(legacyToken.utf8),
            accessible: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        )
        XCTAssertNil(keychainBackend.rawValue(service: OpenDeviceTokenStore.defaultService, account: "legacy-box.example:8443"))

        let loaded = tokenStore.load(host: "legacy-box.example", port: 8443)
        XCTAssertEqual(loaded, legacyToken)
        // Migrated into unified service and cleaned up from legacy service
        XCTAssertEqual(
            keychainBackend.rawValue(service: OpenDeviceTokenStore.defaultService, account: "legacy-box.example:8443"),
            Data(legacyToken.utf8)
        )
        XCTAssertNil(keychainBackend.rawValue(service: OpenDeviceTokenStore.legacyMetalioService, account: "legacy-box.example:8443"))

        // If migration write fails, legacy item is preserved and token is still returned
        let legacyToken2 = "LegacyToken2_12345678901234567890123456789"
        _ = keychainBackend.add(
            service: OpenDeviceTokenStore.legacyMetalioService,
            account: "legacy-keep.example:8443",
            data: Data(legacyToken2.utf8),
            accessible: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        )
        keychainBackend.nextAddStatus = errSecInteractionNotAllowed
        XCTAssertEqual(tokenStore.load(host: "legacy-keep.example", port: 8443), legacyToken2)
        XCTAssertNotNil(keychainBackend.rawValue(service: OpenDeviceTokenStore.legacyMetalioService, account: "legacy-keep.example:8443"))

        // Delete removes from both unified and legacy namespaces
        tokenStore.delete(host: "legacy-keep.example", port: 8443)
        XCTAssertNil(keychainBackend.rawValue(service: OpenDeviceTokenStore.legacyMetalioService, account: "legacy-keep.example:8443"))
    }

    func testClientEnrollRollbackWhenKeychainFailsAndAtomicForget() throws {
        let client = OpenDeviceLANClient(pinStore: pinStore, tokenStore: tokenStore)
        let bundle = try OpenDeviceEnrollmentBundle(
            url: "https://metalio-rb.example:8443/mcp",
            pinStrings: [samplePin1],
            token: sampleToken
        )

        // Simulate Keychain write failure -> pinStore MUST be rolled back!
        keychainBackend.nextAddStatus = errSecAuthFailed
        XCTAssertThrowsError(try client.enroll(bundle: bundle)) { err in
            XCTAssertEqual(err as? OpenDeviceTokenStoreError, .keychainFailure(errSecAuthFailed))
            XCTAssertFalse(err.localizedDescription.contains(sampleToken))
        }
        XCTAssertNil(pinStore.entry(forURL: bundle.url), "Pin enrollment must roll back when Keychain fails")
        XCTAssertNil(client.storedToken(forURL: bundle.url))

        // Succeed normally and then forget atomically
        let entry = try client.enroll(bundle: bundle)
        XCTAssertEqual(entry.host, "metalio-rb.example")
        XCTAssertNotNil(client.enrolledEntry(forURL: bundle.url))
        XCTAssertEqual(client.storedToken(forURL: bundle.url), sampleToken)

        client.forget(url: bundle.url)
        XCTAssertNil(client.enrolledEntry(forURL: bundle.url))
        XCTAssertNil(client.storedToken(forURL: bundle.url))
    }

    // MARK: - 4. device.meta Parsing & Vector / Preset Logo Validation

    func testDeviceMetaValidVectorPresetAndAudioIn() throws {
        let vectorDict: [String: Any] = [
            "v": 1,
            "device_id": "ce6ec956-1111-4222-8333-123456789abc",
            "title": "Metalio E-Ink 4 Plus",
            "chip": "esp32s31",
            "fw_version": "2.0.89+pdsh1",
            "caps": ["mcp", "metalio_elf_app", "audio_in"],
            "logo": [
                "type": "vector",
                "viewbox": 24,
                "bg": "#111827",
                "paths": [
                    ["d": "M12 2L4 7v10l8 5 8-5V7z", "fill": "#22D3EEFF"],
                    ["d": "M12 7v10", "stroke": "#FFFFFF", "stroke_width": 2.5],
                ],
            ],
            "audio_in": [
                "sample_rate": 16000,
                "channels": 1,
                "codecs": ["opus", "l16"],
            ],
        ]
        let meta = try XCTUnwrap(OpenDeviceMeta.parse(vectorDict))
        XCTAssertEqual(meta.deviceId, "ce6ec956-1111-4222-8333-123456789abc")
        XCTAssertEqual(meta.title, "Metalio E-Ink 4 Plus")
        XCTAssertEqual(meta.chip, "esp32s31")
        XCTAssertEqual(meta.fwVersion, "2.0.89+pdsh1")
        XCTAssertEqual(meta.caps, ["mcp", "metalio_elf_app", "audio_in"])
        XCTAssertEqual(meta.audioIn, OpenDeviceAudioInHint(sampleRate: 16000, channels: 1, codecs: ["opus", "l16"]))
        if case .vector(let vec) = meta.logo {
            XCTAssertEqual(vec.viewbox, 24)
            XCTAssertEqual(vec.bg, "#111827")
            XCTAssertEqual(vec.paths.count, 2)
            XCTAssertEqual(vec.paths[1].strokeWidth, 2.5)
        } else {
            XCTFail("Expected valid vector logo")
        }

        // All 9 preset logos parse cleanly
        for preset in OpenDevicePresetLogo.allCases {
            var presetDict = vectorDict
            presetDict["logo"] = ["type": "preset", "name": preset.rawValue]
            let parsed = try XCTUnwrap(OpenDeviceMeta.parse(presetDict))
            XCTAssertEqual(parsed.logo, .preset(preset))
        }
    }

    func testDeviceMetaInvalidLogoDegradesWithoutFailingMeta() throws {
        let base: [String: Any] = [
            "v": 1,
            "device_id": "ce6ec956-1111-4222-8333-123456789abc",
            "title": "Lab Board",
            "chip": "esp32s3",
            "fw_version": "1.0.0",
            "caps": ["mcp"],
        ]

        let invalidLogos: [[String: Any]] = [
            // Disallowed elliptical arc A/a command (`open-device.md` §4.3)
            ["type": "vector", "viewbox": 24, "paths": [["d": "M2 2 A10 10 0 0 1 20 20", "stroke": "#FFFFFF"]]],
            ["type": "vector", "viewbox": 24, "paths": [["d": "M2 2 a5 5 0 0 0 10 10", "fill": "#FFFFFF"]]],
            // Viewbox out of 16..1024 range
            ["type": "vector", "viewbox": 12, "paths": [["d": "M0 0 L10 10", "stroke": "#FFFFFF"]]],
            ["type": "vector", "viewbox": 2048, "paths": [["d": "M0 0 L10 10", "stroke": "#FFFFFF"]]],
            // Coordinate abs > viewbox * 4 (24 * 4 = 96)
            ["type": "vector", "viewbox": 24, "paths": [["d": "M0 0 L97 0", "stroke": "#FFFFFF"]]],
            // Missing both fill and stroke
            ["type": "vector", "viewbox": 24, "paths": [["d": "M0 0 L10 10"]]],
            // Invalid stroke_width (> viewbox/2 or <= 0)
            ["type": "vector", "viewbox": 24, "paths": [["d": "M0 0 L10 10", "stroke": "#FFFFFF", "stroke_width": 13]]],
            ["type": "vector", "viewbox": 24, "paths": [["d": "M0 0 L10 10", "stroke": "#FFFFFF", "stroke_width": 0]]],
            // Bad hex color
            ["type": "vector", "viewbox": 24, "bg": "#FFF", "paths": [["d": "M0 0 L10 10", "fill": "#FFFFFF"]]],
            // Too many paths (> 16)
            ["type": "vector", "viewbox": 24, "paths": Array(repeating: ["d": "M0 0 L1 1", "fill": "#112233"], count: 17)],
            // Too many commands (> 128)
            ["type": "vector", "viewbox": 24, "paths": [["d": "M0 0" + String(repeating: " L1 1", count: 128), "stroke": "#FFFFFF"]]],
            // Oversized > 2048 bytes
            ["type": "vector", "viewbox": 24, "paths": [["d": "M0 0" + String(repeating: " 1", count: 1200), "stroke": "#FFFFFF"]]],
            // Unknown preset or extra key
            ["type": "preset", "name": "unknown_icon"],
            ["type": "preset", "name": "robot", "extra": true],
        ]

        for badLogo in invalidLogos {
            var dict = base
            dict["logo"] = badLogo
            let meta = try XCTUnwrap(OpenDeviceMeta.parse(dict), "Invalid logo must degrade gracefully, not fail device.meta")
            XCTAssertNil(meta.logo, "Invalid logo should have been rejected: \(badLogo)")
        }
    }

    func testDeviceMetaRejectsInvalidRequiredFields() {
        let valid: [String: Any] = [
            "v": 1,
            "device_id": "ce6ec956-1111-4222-8333-123456789abc",
            "title": "Desk Arm",
            "chip": "esp32s3",
            "fw_version": "1.2.0",
            "caps": ["mcp"],
        ]
        XCTAssertNotNil(OpenDeviceMeta.parse(valid))

        let mutations: [(String, Any)] = [
            ("v", 2),
            ("v", true),
            ("device_id", "CE6EC956-1111-4222-8333-123456789ABC"), // uppercase rejected
            ("device_id", "not-a-uuid"),
            ("title", ""),
            ("title", String(repeating: "x", count: 41)),
            ("title", "bad\ntitle"),
            ("chip", "unknown_mcu"),
            ("fw_version", "1.0 invalid"),
            ("caps", ["mcp", "mcp"]), // duplicate cap
            ("caps", ["mcp", "not_a_cap"]),
            ("unexpected_field", "nope"), // closed object rejects extra keys
        ]
        for (key, value) in mutations {
            var bad = valid
            bad[key] = value
            XCTAssertNil(OpenDeviceMeta.parse(bad), "Expected mutation \(key)=\(value) to fail")
        }
    }

    // MARK: - 5. MCP JSON-RPC Framing, SSE, Binary POST & Token Scrubbing

    func testMCPSessionFramingSSEAndGracefulDeviceMetaFallback() async throws {
        let url = URL(string: "https://metalio-sim.example:8443/mcp")!
        let bundle = try OpenDeviceEnrollmentBundle(url: url.absoluteString, pinStrings: [samplePin1], token: sampleToken)
        let client = makeMockClient()
        try client.enroll(bundle: bundle)

        let lock = NSLock()
        var seenMethods: [String] = []
        var seenSessionIDs: [String?] = []

        MockLANURLProtocol.handler = { request in
            XCTAssertEqual(request.value(forHTTPHeaderField: "Authorization"), "Bearer \(self.sampleToken)")
            let bodyData = Self.readBody(from: request)
            let json = (try? JSONSerialization.jsonObject(with: bodyData) as? [String: Any]) ?? [:]
            let method = (json["method"] as? String) ?? ""
            let reqID = json["id"]
            let sid = request.value(forHTTPHeaderField: "Mcp-Session-Id")
            lock.withLock {
                seenMethods.append(method)
                seenSessionIDs.append(sid)
            }

            switch method {
            case "initialize":
                let resp: [String: Any] = ["jsonrpc": "2.0", "id": reqID ?? 1, "result": ["protocolVersion": "2025-06-18"]]
                return (200, ["Content-Type": "application/json", "Mcp-Session-Id": "sess-42"], try JSONSerialization.data(withJSONObject: resp))
            case "notifications/initialized":
                return (202, [:], Data())
            case "tools/list":
                // Respond over SSE (`text/event-stream`) to exercise Streamable HTTP SSE decoding
                let sse = "event: message\ndata: {\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"tools\":[{\"name\":\"device.meta\"},{\"name\":\"metalio.storage\"}]}}\n\n"
                return (200, ["Content-Type": "text/event-stream"], Data(sse.utf8))
            case "tools/call":
                let params = json["params"] as? [String: Any]
                let toolName = params?["name"] as? String
                if toolName == "device.meta" {
                    // Simulate legacy firmware without device.meta -> returns isError: true
                    let resp: [String: Any] = [
                        "jsonrpc": "2.0",
                        "id": reqID ?? 3,
                        "result": ["isError": true, "content": [["type": "text", "text": "unknown tool device.meta"]]],
                    ]
                    return (200, ["Content-Type": "application/json"], try JSONSerialization.data(withJSONObject: resp))
                }
                if toolName == "metalio.storage" {
                    let payloadText = #"{"mounted":true,"totalBytes":1000,"freeBytes":750}"#
                    let resp: [String: Any] = [
                        "jsonrpc": "2.0",
                        "id": reqID ?? 4,
                        "result": ["content": [["type": "text", "text": payloadText]]],
                    ]
                    return (200, ["Content-Type": "application/json"], try JSONSerialization.data(withJSONObject: resp))
                }
                XCTFail("Unexpected tool \(String(describing: toolName))")
                return (400, [:], Data())
            default:
                XCTFail("Unexpected method \(method)")
                return (400, [:], Data())
            }
        }

        let (tools, meta, storage) = try await client.withMCPSession(url: url, token: sampleToken) { session in
            XCTAssertEqual(session.sessionId, "sess-42")
            let tools = try await session.listTools()
            let meta = try await session.fetchDeviceMeta()
            let storage = try await session.callTool(name: "metalio.storage")
            return (tools, meta, storage)
        }

        XCTAssertEqual(tools.count, 2)
        XCTAssertNil(meta, "Unsupported device.meta tool should degrade to nil")
        XCTAssertEqual(storage["mounted"] as? Bool, true)
        XCTAssertEqual((storage["freeBytes"] as? NSNumber)?.intValue, 750)
        XCTAssertEqual(seenMethods, ["initialize", "notifications/initialized", "tools/list", "tools/call", "tools/call"])
        XCTAssertEqual(seenSessionIDs, [nil, "sess-42", "sess-42", "sess-42", "sess-42"])
    }

    func testHTTPErrorsRedirectRejectionAndTokenScrubbing() async throws {
        let url = URL(string: "https://metalio-err.example:8443/mcp")!
        let bundle = try OpenDeviceEnrollmentBundle(url: url.absoluteString, pinStrings: [samplePin1], token: sampleToken)
        let client = makeMockClient()
        try client.enroll(bundle: bundle)

        // 401 Unauthorized
        MockLANURLProtocol.handler = { _ in (401, [:], Data("bad token \(self.sampleToken)".utf8)) }
        do {
            _ = try await client.callTool(url: url, token: sampleToken, name: "metalio.storage")
            XCTFail("Expected unauthorized error")
        } catch let err as OpenDeviceLANError {
            XCTAssertEqual(err, .unauthorized)
            XCTAssertFalse(err.localizedDescription.contains(sampleToken))
        }

        // 403 Forbidden Host
        MockLANURLProtocol.handler = { _ in (403, [:], Data()) }
        do {
            _ = try await client.callTool(url: url, token: sampleToken, name: "metalio.storage")
            XCTFail("Expected forbiddenHost error")
        } catch let err as OpenDeviceLANError {
            XCTAssertEqual(err, .forbiddenHost)
        }

        // 302 Redirect disallowed
        MockLANURLProtocol.handler = { _ in (302, ["Location": "https://attacker.example/steal"], Data()) }
        do {
            _ = try await client.callTool(url: url, token: sampleToken, name: "metalio.storage")
            XCTFail("Expected redirectDisallowed error")
        } catch let err as OpenDeviceLANError {
            XCTAssertEqual(err, .redirectDisallowed(statusCode: 302))
        }

        // 422 JSON error containing echoed token MUST scrub token to [REDACTED]
        MockLANURLProtocol.handler = { _ in
            let body = #"{"ok":false,"code":"checksum_mismatch","message":"echo \#(self.sampleToken) failed"}"#
            return (422, ["Content-Type": "application/json"], Data(body.utf8))
        }
        do {
            _ = try await client.callTool(url: url, token: sampleToken, name: "metalio.storage")
            XCTFail("Expected httpError")
        } catch let err as OpenDeviceLANError {
            if case .httpError(let status, let code, let message) = err {
                XCTAssertEqual(status, 422)
                XCTAssertEqual(code, "checksum_mismatch")
                XCTAssertEqual(message, "echo [REDACTED] failed")
                XCTAssertFalse(err.localizedDescription.contains(sampleToken))
            } else {
                XCTFail("Unexpected error \(err)")
            }
        }
    }

    func testPostBinaryHeadersAndUnenrolledFailClosed() async throws {
        let url = URL(string: "https://metalio-bin.example:8443/mcp")!
        let client = makeMockClient()

        // Unenrolled endpoint MUST fail before any network call
        var requestMade = false
        MockLANURLProtocol.handler = { _ in
            requestMade = true
            return (200, [:], Data())
        }
        do {
            _ = try await client.postBinary(
                mcpURL: url,
                path: "/metalio/apps/upload",
                token: sampleToken,
                body: Data([0x7F, 0x45, 0x4C, 0x46])
            )
            XCTFail("Expected missingPin error")
        } catch let err as OpenDeviceLANError {
            XCTAssertEqual(err, .missingPin)
            XCTAssertFalse(requestMade)
        }

        // Enroll and verify binary POST headers, Authorization protection, and 404 return for caller fallback
        let bundle = try OpenDeviceEnrollmentBundle(url: url.absoluteString, pinStrings: [samplePin1], token: sampleToken)
        try client.enroll(bundle: bundle)

        let payload = Data([0x7F, 0x45, 0x4C, 0x46, 0x01, 0x01, 0x01, 0x00])
        MockLANURLProtocol.handler = { request in
            XCTAssertEqual(request.httpMethod, "POST")
            XCTAssertEqual(request.url?.absoluteString, "https://metalio-bin.example:8443/metalio/apps/upload")
            XCTAssertEqual(request.value(forHTTPHeaderField: "Authorization"), "Bearer \(self.sampleToken)")
            XCTAssertEqual(request.value(forHTTPHeaderField: "Content-Type"), "application/octet-stream")
            XCTAssertNil(request.value(forHTTPHeaderField: "Origin"))
            XCTAssertNil(request.value(forHTTPHeaderField: "X-Injected"))
            XCTAssertEqual(request.value(forHTTPHeaderField: "X-PDSH-App-Id"), "clock_app")
            XCTAssertEqual(Self.readBody(from: request), payload)
            return (404, ["Content-Type": "application/json"], Data(#"{"ok":false,"code":"not_found"}"#.utf8))
        }

        let (status, data) = try await client.postBinary(
            mcpURL: url,
            path: "/metalio/apps/upload",
            token: sampleToken,
            headers: [
                "Authorization": "Bearer spoofed", // must be ignored in favor of real token
                "Origin": "https://evil.example",  // reserved header ignored
                "X-Injected": "bad\r\nheader",     // CRLF header ignored
                "X-PDSH-App-Id": "clock_app",
            ],
            body: payload
        )
        XCTAssertEqual(status, 404)
        XCTAssertFalse(data.isEmpty)
    }

    func testListToolsRejectsMoreThan64Tools() async throws {
        let url = URL(string: "https://metalio-cap.example:8443/mcp")!
        let bundle = try OpenDeviceEnrollmentBundle(url: url.absoluteString, pinStrings: [samplePin1], token: sampleToken)
        let client = makeMockClient()
        try client.enroll(bundle: bundle)

        MockLANURLProtocol.handler = { request in
            let bodyData = Self.readBody(from: request)
            let json = (try? JSONSerialization.jsonObject(with: bodyData) as? [String: Any]) ?? [:]
            let method = (json["method"] as? String) ?? ""
            let reqID = json["id"] ?? 1
            if method == "initialize" {
                let resp: [String: Any] = ["jsonrpc": "2.0", "id": reqID, "result": ["protocolVersion": "2025-06-18"]]
                return (200, ["Content-Type": "application/json"], try JSONSerialization.data(withJSONObject: resp))
            }
            if method == "notifications/initialized" {
                return (202, [:], Data())
            }
            let tooMany = (0..<65).map { ["name": "tool.\($0)"] }
            let resp: [String: Any] = ["jsonrpc": "2.0", "id": reqID, "result": ["tools": tooMany]]
            return (200, ["Content-Type": "application/json"], try JSONSerialization.data(withJSONObject: resp))
        }

        do {
            _ = try await client.withMCPSession(url: url, token: sampleToken) { session in
                try await session.listTools()
            }
            XCTFail("Expected invalidResponse for > 64 tools")
        } catch let err as OpenDeviceLANError {
            if case .invalidResponse(let detail) = err {
                XCTAssertTrue(detail.contains("64"))
            } else {
                XCTFail("Unexpected error \(err)")
            }
        }
    }

    // MARK: - 6. Round 2 Hardening Regression Tests (SSE, Body Cap, Cancellation/Leaks, Hygiene)

    func testSSEMultiLineDataCRLFCommentsAndInterleavedNotifications() async throws {
        // Multi-line data: event with CRLF line endings, SSE comment, and interleaved notifications before & after
        let multiLineSSE = [
            ": keepalive comment",
            "event: message",
            "data: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{\"pct\":50}}",
            "",
            "event: message",
            "data: {",
            "data:   \"jsonrpc\": \"2.0\",",
            "data:   \"id\": 2,",
            "data:   \"result\": {",
            "data:     \"mounted\": true,",
            "data:     \"freeBytes\": 4096",
            "data:   }",
            "data: }",
            "",
            "event: message",
            "data: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{\"pct\":100}}",
            "",
        ].joined(separator: "\r\n")

        let decoded = try XCTUnwrap(
            OpenDeviceLANClient.decodeJSONRPCResponse(
                data: Data(multiLineSSE.utf8),
                contentType: "text/event-stream; charset=utf-8"
            )
        )
        XCTAssertEqual((decoded["id"] as? NSNumber)?.intValue, 2)
        let resultObj = try XCTUnwrap(decoded["result"] as? [String: Any])
        XCTAssertEqual(resultObj["mounted"] as? Bool, true)
        XCTAssertEqual((resultObj["freeBytes"] as? NSNumber)?.intValue, 4096)

        // End-to-end session test with multi-line SSE and whitespace-padded Mcp-Session-Id
        let url = URL(string: "https://metalio-sse.example:8443/mcp")!
        let bundle = try OpenDeviceEnrollmentBundle(url: url.absoluteString, pinStrings: [samplePin1], token: sampleToken)
        let client = makeMockClient()
        try client.enroll(bundle: bundle)

        let lock = NSLock()
        var capturedSessionIDs: [String?] = []
        MockLANURLProtocol.handler = { request in
            let bodyData = Self.readBody(from: request)
            let json = (try? JSONSerialization.jsonObject(with: bodyData) as? [String: Any]) ?? [:]
            let method = (json["method"] as? String) ?? ""
            lock.withLock { capturedSessionIDs.append(request.value(forHTTPHeaderField: "Mcp-Session-Id")) }
            if method == "initialize" {
                let resp: [String: Any] = ["jsonrpc": "2.0", "id": 1, "result": ["protocolVersion": "2025-06-18"]]
                return (200, ["Content-Type": "application/json", "Mcp-Session-Id": "  sess-trim-99  "], try JSONSerialization.data(withJSONObject: resp))
            }
            if method == "notifications/initialized" {
                return (202, [:], Data())
            }
            return (200, ["Content-Type": "text/event-stream"], Data(multiLineSSE.utf8))
        }

        let res = try await client.callTool(url: url, token: sampleToken, name: "metalio.storage")
        XCTAssertEqual(res["mounted"] as? Bool, true)
        XCTAssertEqual(capturedSessionIDs, [nil, "sess-trim-99", "sess-trim-99"])
    }

    func testResponseBodySizeCapPreventsOOM() async throws {
        let url = URL(string: "https://metalio-oom.example:8443/mcp")!
        let bundle = try OpenDeviceEnrollmentBundle(url: url.absoluteString, pinStrings: [samplePin1], token: sampleToken)
        let cappedClient = makeMockClient(maxResponseBytes: 256)
        try cappedClient.enroll(bundle: bundle)

        // 1. Streaming oversized body (no Content-Length header) aborted at cap
        let oversizedPayload = Data(repeating: 0x41, count: 1024)
        MockLANURLProtocol.handler = { _ in
            (200, ["Content-Type": "application/json"], oversizedPayload)
        }
        do {
            _ = try await cappedClient.postBinary(
                mcpURL: url,
                path: "/metalio/apps/upload",
                token: sampleToken,
                body: Data([0x7F, 0x45, 0x4C, 0x46])
            )
            XCTFail("Expected invalidResponse for oversized streaming response")
        } catch let err as OpenDeviceLANError {
            if case .invalidResponse(let detail) = err {
                XCTAssertTrue(detail.contains("256"), "Expected cap message, got: \(detail)")
            } else {
                XCTFail("Unexpected error: \(err)")
            }
        }

        // 2. Oversized Content-Length rejected immediately before buffering
        MockLANURLProtocol.handler = { _ in
            (200, ["Content-Type": "application/json", "Content-Length": "999999999"], Data("{}".utf8))
        }
        do {
            _ = try await cappedClient.postBinary(
                mcpURL: url,
                path: "/metalio/apps/upload",
                token: sampleToken,
                body: Data([0x7F, 0x45, 0x4C, 0x46])
            )
            XCTFail("Expected invalidResponse for oversized Content-Length")
        } catch let err as OpenDeviceLANError {
            if case .invalidResponse(let detail) = err {
                XCTAssertTrue(detail.contains("256"))
            } else {
                XCTFail("Unexpected error: \(err)")
            }
        }

        // 3. Oversized audio_in.codecs degrades cleanly without failing device.meta
        let metaDict: [String: Any] = [
            "v": 1,
            "device_id": "ce6ec956-1111-4222-8333-123456789abc",
            "title": "Audio Box",
            "chip": "esp32s3",
            "fw_version": "1.0.0",
            "caps": ["mcp", "audio_in"],
            "audio_in": [
                "sample_rate": 16000,
                "channels": 1,
                "codecs": Array(repeating: "opus", count: 17),
            ],
        ]
        let parsed = try XCTUnwrap(OpenDeviceMeta.parse(metaDict))
        XCTAssertNil(parsed.audioIn, "Excessive audio_in.codecs (>16) must degrade cleanly to nil")
    }

    func testSessionInvalidatedOnNormalErrorAndTaskCancellation() async throws {
        let url = URL(string: "https://metalio-life.example:8443/mcp")!
        let bundle = try OpenDeviceEnrollmentBundle(url: url.absoluteString, pinStrings: [samplePin1], token: sampleToken)

        final class WeakDelegateBox: @unchecked Sendable {
            private let lock = NSLock()
            private var _delegate: OpenDeviceStrictPinnedDelegate?
            private weak var _weakDelegate: OpenDeviceStrictPinnedDelegate?
            func track(_ d: OpenDeviceStrictPinnedDelegate) {
                lock.withLock { _weakDelegate = d }
            }
            var isAlive: Bool {
                lock.withLock { _weakDelegate != nil }
            }
        }

        let spy = WeakDelegateBox()
        let client = OpenDeviceLANClient(
            pinStore: pinStore,
            tokenStore: tokenStore,
            sessionFactory: { endpoint, requestTimeout, resourceTimeout, store in
                let cfg = OpenDeviceStrictPinnedDelegate.makeSessionConfiguration(
                    requestTimeout: requestTimeout,
                    resourceTimeout: resourceTimeout
                )
                cfg.protocolClasses = [MockLANURLProtocol.self]
                let delegate = OpenDeviceStrictPinnedDelegate(expectedEndpoint: endpoint, pinStore: store)
                spy.track(delegate)
                let session = URLSession(configuration: cfg, delegate: delegate, delegateQueue: nil)
                return (session, delegate)
            }
        )
        try client.enroll(bundle: bundle)

        // 1. Normal completion invalidates session and releases delegate
        MockLANURLProtocol.handler = { _ in (200, ["Content-Type": "application/json"], Data("{\"ok\":true}".utf8)) }
        _ = try await client.postBinary(mcpURL: url, path: "/metalio/apps/upload", token: sampleToken, body: Data([1, 2]))
        try await waitUntil("delegate released after normal completion") { !spy.isAlive }

        // 2. Error path invalidates session and releases delegate
        MockLANURLProtocol.handler = { _ in (500, [:], Data("boom".utf8)) }
        _ = try await client.postBinary(mcpURL: url, path: "/metalio/apps/upload", token: sampleToken, body: Data([1, 2]))
        try await waitUntil("delegate released after error response") { !spy.isAlive }

        // 3. In-flight Swift Task cancellation calls invalidateAndCancel(), stops protocol loading,
        //    propagates CancellationError, and releases delegate immediately.
        MockBlockingURLProtocol.reset()
        let cancelSpy = WeakDelegateBox()
        let blockingClient = OpenDeviceLANClient(
            pinStore: pinStore,
            tokenStore: tokenStore,
            sessionFactory: { endpoint, requestTimeout, resourceTimeout, store in
                let cfg = OpenDeviceStrictPinnedDelegate.makeSessionConfiguration(
                    requestTimeout: requestTimeout,
                    resourceTimeout: resourceTimeout
                )
                cfg.protocolClasses = [MockBlockingURLProtocol.self]
                let delegate = OpenDeviceStrictPinnedDelegate(expectedEndpoint: endpoint, pinStore: store)
                cancelSpy.track(delegate)
                let session = URLSession(configuration: cfg, delegate: delegate, delegateQueue: nil)
                return (session, delegate)
            }
        )

        let inFlight = Task {
            try await blockingClient.postBinary(
                mcpURL: url,
                path: "/metalio/apps/upload",
                token: sampleToken,
                body: Data([0x7F, 0x45, 0x4C, 0x46])
            )
        }
        try await waitUntil("request entered blocking protocol") { MockBlockingURLProtocol.didStart }
        inFlight.cancel()
        do {
            _ = try await inFlight.value
            XCTFail("Expected CancellationError when task is cancelled in flight")
        } catch is CancellationError {
            // Expected
        } catch {
            XCTFail("Expected CancellationError, got \(error)")
        }
        try await waitUntil("protocol stopLoading called on cancel") { MockBlockingURLProtocol.didStop }
        try await waitUntil("delegate released after cancellation") { !cancelSpy.isAlive }
    }

    func testTokenScrubbingSiblingURLHardeningAndCanonicalHostLookup() throws {
        // Token with punctuation is scrubbed in both raw and RFC 3986 percent-encoded forms
        let trickyToken = "tok+with/special!chars=0123456789ABCDEF"
        let encodedToken = OpenDeviceLANClient.rfc3986Encode(trickyToken)
        XCTAssertNotEqual(encodedToken, trickyToken)
        let msg = "raw=\(trickyToken) enc=\(encodedToken)"
        let scrubbed = OpenDeviceLANClient.scrubToken(msg, token: trickyToken)
        XCTAssertFalse(scrubbed.contains(trickyToken))
        XCTAssertFalse(scrubbed.contains(encodedToken))
        XCTAssertEqual(scrubbed, "raw=[REDACTED] enc=[REDACTED]")

        // siblingURL rejects traversal, query, fragment, and CRLF
        let baseMCP = URL(string: "https://metalio-01.example:8443/mcp")!
        XCTAssertEqual(
            try OpenDeviceLANClient.siblingURL(fromMCPURL: baseMCP, path: "/metalio/apps/upload").absoluteString,
            "https://metalio-01.example:8443/metalio/apps/upload"
        )
        for badPath in ["relative/path", "/../etc/passwd", "/upload?foo=1", "/upload#frag", "/upload\r\nX-Bad: 1"] {
            XCTAssertThrowsError(try OpenDeviceLANClient.siblingURL(fromMCPURL: baseMCP, path: badPath)) { err in
                XCTAssertEqual(err as? OpenDeviceLANError, .invalidEndpoint)
            }
        }

        // enrolledEntry(forHost:) canonicalizes mixed case and trailing dot
        let client = OpenDeviceLANClient(pinStore: pinStore, tokenStore: tokenStore)
        let bundle = try OpenDeviceEnrollmentBundle(
            url: "https://metalio-case.example:8443/mcp",
            pinStrings: [samplePin1],
            token: sampleToken
        )
        try client.enroll(bundle: bundle)
        XCTAssertEqual(client.enrolledEntry(forHost: "METALIO-CASE.EXAMPLE.")?.url, bundle.url)
        XCTAssertNil(client.enrolledEntry(forHost: "192.168.1.50"))
    }

    private func waitUntil(
        _ description: String,
        timeoutSeconds: TimeInterval = 3.0,
        condition: @escaping () -> Bool
    ) async throws {
        let deadline = Date().addingTimeInterval(timeoutSeconds)
        while Date() < deadline {
            if condition() { return }
            try await Task.sleep(nanoseconds: 20_000_000)
        }
        XCTFail("Timed out waiting for: \(description)")
    }

    // MARK: - Helpers

    private func makeMockClient(maxResponseBytes: Int = OpenDeviceLANClient.maxResponseBytes) -> OpenDeviceLANClient {
        OpenDeviceLANClient(
            pinStore: pinStore,
            tokenStore: tokenStore,
            maxResponseBytes: maxResponseBytes,
            sessionFactory: { endpoint, requestTimeout, resourceTimeout, store in
                let cfg = OpenDeviceStrictPinnedDelegate.makeSessionConfiguration(
                    requestTimeout: requestTimeout,
                    resourceTimeout: resourceTimeout
                )
                cfg.protocolClasses = [MockLANURLProtocol.self]
                let delegate = OpenDeviceStrictPinnedDelegate(expectedEndpoint: endpoint, pinStore: store)
                let session = URLSession(configuration: cfg, delegate: delegate, delegateQueue: nil)
                return (session, delegate)
            }
        )
    }

    private static func readBody(from request: URLRequest) -> Data {
        if let body = request.httpBody { return body }
        guard let stream = request.httpBodyStream else { return Data() }
        stream.open()
        defer { stream.close() }
        var data = Data()
        var buffer = [UInt8](repeating: 0, count: 4096)
        while stream.hasBytesAvailable {
            let count = stream.read(&buffer, maxLength: buffer.count)
            if count > 0 {
                data.append(buffer, count: count)
            } else {
                break
            }
        }
        return data
    }
}

// MARK: - Deterministic In-Memory Keychain Backend

private final class MockKeychainBackend: OpenDeviceKeychainBackend, @unchecked Sendable {
    private struct Item {
        let data: Data
        let accessible: String
    }

    private let lock = NSLock()
    private var storage: [String: [String: Item]] = [:]
    var nextAddStatus: OSStatus?

    func add(service: String, account: String, data: Data, accessible: CFString) -> OSStatus {
        lock.withLock {
            if let forced = nextAddStatus {
                nextAddStatus = nil
                return forced
            }
            var svc = storage[service] ?? [:]
            if svc[account] != nil {
                return errSecDuplicateItem
            }
            svc[account] = Item(data: data, accessible: accessible as String)
            storage[service] = svc
            return errSecSuccess
        }
    }

    func copy(service: String, account: String) -> (OSStatus, Data?) {
        lock.withLock {
            guard let item = storage[service]?[account] else {
                return (errSecItemNotFound, nil)
            }
            return (errSecSuccess, item.data)
        }
    }

    func delete(service: String, account: String?) -> OSStatus {
        lock.withLock {
            if let account {
                storage[service]?.removeValue(forKey: account)
            } else {
                storage.removeValue(forKey: service)
            }
            return errSecSuccess
        }
    }

    func rawValue(service: String, account: String) -> Data? {
        lock.withLock { storage[service]?[account]?.data }
    }

    func accessibility(service: String, account: String) -> String? {
        lock.withLock { storage[service]?[account]?.accessible }
    }
}

// MARK: - Mock URLProtocol for Deterministic MCP & Binary POST Tests

private final class MockLANURLProtocol: URLProtocol {
    private static let lock = NSLock()
    private static var _handler: ((URLRequest) throws -> (Int, [String: String], Data))?

    static var handler: ((URLRequest) throws -> (Int, [String: String], Data))? {
        get { lock.withLock { _handler } }
        set { lock.withLock { _handler = newValue } }
    }

    static func reset() {
        handler = nil
    }

    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func startLoading() {
        guard let handler = Self.handler, let url = request.url else {
            client?.urlProtocol(self, didFailWithError: URLError(.cannotConnectToHost))
            return
        }
        do {
            let (status, headers, body) = try handler(request)
            let response = HTTPURLResponse(
                url: url,
                statusCode: status,
                httpVersion: "HTTP/1.1",
                headerFields: headers
            )!
            client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
            if !body.isEmpty {
                client?.urlProtocol(self, didLoad: body)
            }
            client?.urlProtocolDidFinishLoading(self)
        } catch {
            client?.urlProtocol(self, didFailWithError: error)
        }
    }

    override func stopLoading() {}
}

private final class MockBlockingURLProtocol: URLProtocol {
    private static let lock = NSLock()
    private static var _didStart = false
    private static var _didStop = false

    static var didStart: Bool { lock.withLock { _didStart } }
    static var didStop: Bool { lock.withLock { _didStop } }

    static func reset() {
        lock.withLock {
            _didStart = false
            _didStop = false
        }
    }

    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func startLoading() {
        Self.lock.withLock { Self._didStart = true }
        // Intentionally never finishes until cancelled by session.invalidateAndCancel()
    }

    override func stopLoading() {
        Self.lock.withLock { Self._didStop = true }
    }
}

private final class DummyAuthChallengeSender: NSObject, URLAuthenticationChallengeSender {
    func use(_ credential: URLCredential, for challenge: URLAuthenticationChallenge) {}
    func continueWithoutCredential(for challenge: URLAuthenticationChallenge) {}
    func cancel(_ challenge: URLAuthenticationChallenge) {}
}

// MARK: - Minimal Pure-Swift X.509 DER Builder for Strict Delegate Tests

private enum TestCertFactory {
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
        dnsNames: [String]?,
        notBefore: Date,
        notAfter: Date,
        ekuOIDs: [[UInt8]]?
    ) -> Data {
        var seedBytes = [UInt8](repeating: 0, count: 32)
        seedBytes[31] = max(1, spkiSeed)
        let privateKey = try! P256.Signing.PrivateKey(rawRepresentation: Data(seedBytes))
        let pubX963 = Array(privateKey.publicKey.x963Representation)

        let version = tlv(0xA0, tlv(0x02, [0x02]))
        let serial = tlv(0x02, [0x01, spkiSeed])
        let sigAlg = sequence(oid(oidECDSAWithSHA256))
        let name = sequence(tlv(0x31, sequence(oid(oidCN) + tlv(0x0C, Array("test-device".utf8)))))
        let validity = sequence(asn1Time(notBefore) + asn1Time(notAfter))
        let spki = sequence(sequence(oid(oidECPublicKey) + oid(oidPrime256v1)) + bitString(pubX963))

        var tbsBody = version + serial + sigAlg + name + validity + name + spki
        var extensions: [UInt8] = []
        if let dnsNames {
            var sanBody: [UInt8] = []
            for dns in dnsNames { sanBody += tlv(0x82, Array(dns.utf8)) }
            extensions += sequence(oid(oidSAN) + tlv(0x04, sequence(sanBody)))
        }
        if let ekuOIDs {
            var ekuBody: [UInt8] = []
            for item in ekuOIDs { ekuBody += oid(item) }
            extensions += sequence(oid(oidEKU) + tlv(0x04, sequence(ekuBody)))
        }
        if !extensions.isEmpty {
            tbsBody += tlv(0xA3, sequence(extensions))
        }
        let tbs = sequence(tbsBody)
        let signature = try! privateKey.signature(for: Data(tbs)).derRepresentation
        return Data(sequence(tbs + sigAlg + bitString(Array(signature))))
    }

    private static func asn1Time(_ date: Date) -> [UInt8] {
        let formatter = DateFormatter()
        formatter.calendar = Calendar(identifier: .gregorian)
        formatter.timeZone = TimeZone(secondsFromGMT: 0)
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.dateFormat = "yyMMddHHmmss'Z'"
        return tlv(0x17, Array(formatter.string(from: date).utf8))
    }

    private static func sequence(_ body: [UInt8]) -> [UInt8] { tlv(0x30, body) }
    private static func oid(_ bytes: [UInt8]) -> [UInt8] { tlv(0x06, bytes) }
    private static func bitString(_ bytes: [UInt8]) -> [UInt8] { tlv(0x03, [0x00] + bytes) }
    private static func tlv(_ tag: UInt8, _ content: [UInt8]) -> [UInt8] { [tag] + derLength(content.count) + content }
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
