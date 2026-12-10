// SPDX-License-Identifier: MIT
import XCTest
@testable import PhoneDSHLAN

/// Drives the real `pdsh-enroll-v1` and `pdsh-lan-pair-v1` decoders/encoders with the shared
/// valid and invalid goldens (`spec/device/v1/golden/open-device-*.json`).
final class OpenDeviceGoldenTests: XCTestCase {
    private struct Case {
        let name: String
        let expect: String
        let payload: String
        let fields: [String: Any]
    }

    private static func repoRoot() -> URL? {
        var directory = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
        for _ in 0..<8 {
            if FileManager.default.fileExists(
                atPath: directory.appendingPathComponent("spec/device/v1/golden").path
            ) {
                return directory
            }
            directory = directory.deletingLastPathComponent()
        }
        return nil
    }

    private func golden(_ relative: String) throws -> [String: Any] {
        let root = try XCTUnwrap(Self.repoRoot(), "repository root not found")
        let data = try Data(contentsOf: root.appendingPathComponent(relative))
        return try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: Any])
    }

    private func cases(_ raw: [[String: Any]]) -> [Case] {
        raw.compactMap { item in
            guard let name = item["name"] as? String,
                  let expect = item["expect"] as? String,
                  let payload = item["payload"] as? String else { return nil }
            return Case(name: name, expect: expect, payload: payload, fields: item)
        }
    }

    func testEnrollmentGoldenVectors() throws {
        let document = try golden("spec/device/v1/golden/open-device-enrollment.json")
        let rawCases = try XCTUnwrap(document["cases"] as? [[String: Any]])
        for item in cases(rawCases) {
            switch item.expect {
            case "valid":
                let bundle = try OpenDeviceEnrollmentBundle.parse(item.payload)
                XCTAssertEqual(bundle.host, item.fields["host"] as? String, item.name)
                XCTAssertEqual(bundle.port, item.fields["port"] as? Int, item.name)
                XCTAssertEqual(bundle.pinStrings, item.fields["pins"] as? [String], item.name)
                XCTAssertEqual(bundle.token, item.fields["token"] as? String, item.name)
            case "invalid":
                XCTAssertThrowsError(try OpenDeviceEnrollmentBundle.parse(item.payload), item.name)
            default:
                XCTFail("unknown expect for \(item.name)")
            }
        }
    }

    func testLanPairRequestGoldenVectors() throws {
        let document = try golden("spec/device/v1/golden/open-device-lan-pair.json")
        let rawCases = try XCTUnwrap(document["request"] as? [[String: Any]])
        for item in cases(rawCases) {
            switch item.expect {
            case "valid":
                let request = try OpenDeviceLanPairRequest.parse(item.payload)
                XCTAssertEqual(request.clientName, item.fields["clientName"] as? String, item.name)
                XCTAssertEqual(request.pairSecret, item.fields["pairSecret"] as? String, item.name)
                XCTAssertEqual(String(decoding: request.encoded, as: UTF8.self), item.payload, item.name)
            case "invalid":
                XCTAssertThrowsError(try OpenDeviceLanPairRequest.parse(item.payload), item.name)
            default:
                XCTFail("unknown expect for \(item.name)")
            }
        }
    }

    func testLanPairPollGoldenVectors() throws {
        let document = try golden("spec/device/v1/golden/open-device-lan-pair.json")
        let rawCases = try XCTUnwrap(document["poll"] as? [[String: Any]])
        for item in cases(rawCases) {
            switch item.expect {
            case "valid":
                let poll = try OpenDeviceLanPairPoll.parse(item.payload)
                XCTAssertEqual(poll.pairSecret, item.fields["pairSecret"] as? String, item.name)
                XCTAssertEqual(String(decoding: poll.encoded, as: UTF8.self), item.payload, item.name)
            case "invalid":
                XCTAssertThrowsError(try OpenDeviceLanPairPoll.parse(item.payload), item.name)
            default:
                XCTFail("unknown expect for \(item.name)")
            }
        }
    }

    func testLanPairResponseGoldenVectors() throws {
        let document = try golden("spec/device/v1/golden/open-device-lan-pair.json")
        let rawCases = try XCTUnwrap(document["response"] as? [[String: Any]])
        for item in cases(rawCases) {
            switch item.expect {
            case "valid":
                let response = try OpenDeviceLanPairResponse.parse(item.payload)
                let expected = item.fields["status"] as? String
                switch response {
                case .pending:
                    XCTAssertEqual(expected, "pending", item.name)
                case .denied:
                    XCTAssertEqual(expected, "denied", item.name)
                case .expired:
                    XCTAssertEqual(expected, "expired", item.name)
                case .error:
                    XCTAssertNil(expected, item.name)
                case .approved(let bundle):
                    XCTAssertEqual(expected, "approved", item.name)
                    XCTAssertEqual(bundle.host, item.fields["host"] as? String, item.name)
                    XCTAssertEqual(bundle.port, item.fields["port"] as? Int, item.name)
                    XCTAssertEqual(bundle.pinStrings, item.fields["pins"] as? [String], item.name)
                }
            case "invalid":
                XCTAssertThrowsError(try OpenDeviceLanPairResponse.parse(item.payload), item.name)
            default:
                XCTFail("unknown expect for \(item.name)")
            }
        }
    }

    func testEnrollmentRoundTrip() throws {
        let pin = "sha256/47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU="
        let token = "pdsh_secret_token_0123456789ABCDEF!@#$%"
        let bundle = try OpenDeviceEnrollmentBundle(
            url: "https://metalio-000001.local:8443/mcp",
            pinStrings: [pin],
            token: token
        )
        XCTAssertEqual(bundle.host, "metalio-000001.local")
        XCTAssertEqual(bundle.port, 8443)
        XCTAssertFalse(bundle.description.contains(token))
    }
}
