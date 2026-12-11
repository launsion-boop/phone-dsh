// SPDX-License-Identifier: MIT
import Foundation
import XCTest
@testable import PhoneDSHADB

/// The DEBUG telemetry mirror: a device build whose collector origin is wrong,
/// unreachable or ATS-denied used to leave nothing behind at all, because the
/// ring buffer dies with the process and `POST /ingest`'s completion handler was
/// `{ _, _, _ in }`. These tests pin the two pieces that make the file — and the
/// interface table recorded with it — trustworthy.
final class ADBTelemetryMirrorTests: XCTestCase {
    func testDebugLogLineIsOneNewlineTerminatedJSONObject() throws {
        let line = try XCTUnwrap(ADBTelemetry.debugLogLine([
            "event": "lan.scan.start",
            "ts_ms": 42,
        ]))
        XCTAssertEqual(line.last, 0x0A)
        // Exactly one newline: an event containing a multi-line string must not
        // split into two unparsable JSONL rows.
        XCTAssertEqual(line.filter { $0 == 0x0A }.count, 1)
        let object = try XCTUnwrap(
            try JSONSerialization.jsonObject(with: line) as? [String: Any]
        )
        XCTAssertEqual(object["event"] as? String, "lan.scan.start")
        XCTAssertEqual(object["ts_ms"] as? Int, 42)
    }

    func testDebugLogLineStaysOneRowEvenWithNewlinesInAField() throws {
        let line = try XCTUnwrap(ADBTelemetry.debugLogLine([
            "event": "app.memory_warning",
            "detail": "line one\nline two\r\nline three",
        ]))
        XCTAssertEqual(line.filter { $0 == 0x0A }.count, 1)
        XCTAssertNoThrow(try JSONSerialization.jsonObject(with: line))
    }

    func testDebugLogLineRefusesANonJSONPayload() {
        // A JSONL row that cannot be parsed costs more than a missing event.
        XCTAssertNil(ADBTelemetry.debugLogLine(["bad": Date()]))
    }

    func testRotationHappensBeforeTheCapIsCrossedNotAfter() {
        let cap = ADBTelemetry.debugLogMaximumBytes
        XCTAssertEqual(cap, 2 * 1024 * 1024)
        XCTAssertFalse(ADBTelemetry.shouldRotate(currentBytes: 0, appending: cap + 1))
        XCTAssertFalse(ADBTelemetry.shouldRotate(currentBytes: cap - 10, appending: 10))
        XCTAssertTrue(ADBTelemetry.shouldRotate(currentBytes: cap - 10, appending: 11))
        XCTAssertTrue(ADBTelemetry.shouldRotate(currentBytes: cap, appending: 1))
    }

    func testNetworkInterfacesReportsNamesAddressesAndFlags() throws {
        let rows = ADBTelemetry.networkInterfaces()
        XCTAssertFalse(rows.isEmpty)
        // The loopback entry is present on every platform this ships to and
        // carries the three fields a "why can't the device reach X" reader needs.
        let loopback = try XCTUnwrap(rows.first { ($0["name"] as? String) == "lo0" })
        let flags = try XCTUnwrap(loopback["flags"] as? String)
        XCTAssertTrue(flags.contains("UP"))
        XCTAssertTrue(flags.contains("LOOPBACK"))
        XCTAssertNotNil(loopback["ifa_flags"] as? Int)
        let addresses = try XCTUnwrap(loopback["ipv4"] as? [String])
        XCTAssertEqual(addresses.first, "127.0.0.1")
    }

    func testPointToPointTunnelsAreNamedByTheirFlags() throws {
        // A VPN `utun*` is what silently changes the answer to both "why is no
        // device discovered" and "why does the collector POST time out", so the
        // flag text — not the name — decides how it reads in a report.
        let rows = ADBTelemetry.networkInterfaces()
        for row in rows where (row["name"] as? String)?.hasPrefix("utun") == true {
            let flags = try XCTUnwrap(row["flags"] as? String)
            XCTAssertTrue(flags.contains("POINTOPOINT"), "utun rows must be POINTOPOINT: \(flags)")
        }
    }

    func testRecordedEventReachesTheDocumentsMirror() throws {
        // The whole point of the file: `devicectl device copy from` finds the
        // event even though the collector never answered.
        let url = try XCTUnwrap(ADBTelemetry.debugLogURL())
        XCTAssertEqual(url.lastPathComponent, ADBTelemetry.debugLogFileName)
        let before = (try? Data(contentsOf: url)) ?? Data()

        ADBTelemetry.record("test.mirror", fields: ["answer": 42])
        ADBTelemetry.flushForTesting()

        let after = try Data(contentsOf: url)
        XCTAssertGreaterThan(after.count, before.count)
        let rows = after.split(separator: 0x0A)
        let last = try XCTUnwrap(rows.last)
        let object = try XCTUnwrap(
            try JSONSerialization.jsonObject(with: Data(last)) as? [String: Any]
        )
        XCTAssertEqual(object["event"] as? String, "test.mirror")
        XCTAssertEqual(object["answer"] as? Int, 42)
        XCTAssertEqual(object["app_id"] as? String, "phone-dsh")
        XCTAssertEqual(object["platform"] as? String, "ios")
        XCTAssertNotNil(object["ts_ms"] as? Int)
    }
}
