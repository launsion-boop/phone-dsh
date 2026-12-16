// SPDX-License-Identifier: MIT
// spec/v1/gateway-security.md §5 "Classes" (PC-20261216-private-lan-egress).
// The shared egress vectors judge the real admission point
// (`GatewaySessionCoordinator.isAllowed`) and, for denials, the full gateway.

import Foundation
import XCTest
import PhoneDSHAgentCore
@testable import PhoneDSHGateway

final class PrivateLANEgressGoldenTests: XCTestCase {
    private var root: URL {
        URL(fileURLWithPath: #filePath).deletingLastPathComponent()
            .deletingLastPathComponent().deletingLastPathComponent()
    }

    private func vector(_ number: Int) throws -> (url: URL, allow: [String], dispatch: String) {
        let file = root.appendingPathComponent(String(format: "spec/v1/golden/gateway/egress-%03d.json", number))
        let doc = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(contentsOf: file)) as? [String: Any])
        let input = try XCTUnwrap(doc["input"] as? [String: Any])
        let expect = try XCTUnwrap(doc["expect"] as? [String: Any])
        return (try XCTUnwrap(URL(string: try XCTUnwrap(input["url"] as? String))),
                try XCTUnwrap(input["allowlist"] as? [String]),
                try XCTUnwrap(expect["dispatch"] as? String))
    }

    func testSharedVectorsJudgeTheAdmissionPoint() throws {
        for number in [3] + Array(8...13) {
            let v = try vector(number)
            let coordinator = GatewaySessionCoordinator(allowedHosts: v.allow.compactMap(GatewayHostRule.init(rawValue:)))
            XCTAssertEqual(coordinator.isAllowed(v.url), v.dispatch == "allow", "egress-\(number) \(v.url)")
        }
    }

    func testDeniedVectorsNeverReachASocketThroughTheGateway() async throws {
        struct NoCredential: CredentialProvider {
            func credential(for scope: CredentialScope) async throws -> Credential { .none }
            func invalidate(_ credential: Credential, for scope: CredentialScope) async {}
        }
        for number in [3, 10, 12, 13] {
            let v = try vector(number)
            let gateway = ModelGateway(
                configuration: ModelGatewayConfiguration(allowedUpstreamHosts: Set(v.allow),
                                                         responseLogQuotaBytes: 1_000_000,
                                                         upstreamRequestTimeout: 2),
                credentialProvider: NoCredential())
            var denied = false
            do {
                for try await _ in gateway.handle(GatewayRequest(method: "GET", url: v.url)) {}
            } catch let error as ModelGatewayError {
                if case .hostNotAllowed = error { denied = true }
            }
            await gateway.shutdown()
            XCTAssertTrue(denied, "egress-\(number) must fail host_not_allowed before any socket")
        }
    }

    func testLiteralClassBoundaries() {
        let yes = ["10.0.0.1", "172.16.0.1", "172.31.255.255", "192.168.0.1", "169.254.1.1",
                   "100.64.0.1", "100.127.255.255", "fd00::1", "[fd12:3456::1]", "fe80::1",
                   "::ffff:192.168.1.2", "::ffff:c0a8:0102"]
        let no = ["127.0.0.1", "::1", "localhost", "0.0.0.0", "::", "8.8.8.8", "172.32.0.1",
                  "172.15.255.255", "100.128.0.1", "192.169.0.1", "010.0.0.1", "10.1", "0x0a.0.0.1",
                  "10.0.0.256", "10.0.0.1.example.invalid", "printer.local", "fe80::1%en0",
                  "::ffff:127.0.0.1", "ff02::1", "fec0::1", "1:2:3:4:5:6:7:8:9", "fd00:::1"]
        for host in yes { XCTAssertTrue(PrivateNetworkAddress.isPrivateLANLiteral(host), host) }
        for host in no { XCTAssertFalse(PrivateNetworkAddress.isPrivateLANLiteral(host), host) }
    }
}
