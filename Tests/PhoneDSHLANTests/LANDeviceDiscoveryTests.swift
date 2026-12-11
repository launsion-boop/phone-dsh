// SPDX-License-Identifier: MIT
// lan-mcp.md discovery: a service's address and its TXT record arrive in
// separate callbacks, and on iOS 27 the TXT record of `Metalio E-Ink 4 Plus`
// arrived *after* `netServiceDidResolveAddress`. Discovery that reads both in
// one callback drops that device; these tests drive the merge with that order,
// plus the strict validation that must stay intact.

import Foundation
import XCTest
@testable import PhoneDSHLAN

final class LANDeviceDiscoveryTableTests: XCTestCase {
    /// `profile=pdsh-mcp-1` in the DNS-SD wire form `NetService` publishes.
    private func txt(_ entries: [String]) -> Data {
        var data = Data()
        for entry in entries {
            let bytes = Array(entry.utf8)
            data.append(UInt8(bytes.count))
            data.append(contentsOf: bytes)
        }
        return data
    }

    private let metalioName = "Metalio E-Ink 4 Plus"
    private let metalioHost = "metalio-d02cc6.local."
    private let metalioPort = 8443

    func testLateTXTRecordEmitsCandidate() throws {
        var table = LANDiscoveryTable()
        // 1. the address resolves first — no TXT record yet, so no candidate.
        table.resolve(name: metalioName, host: metalioHost, port: metalioPort)
        table.applyAddressTXT(name: metalioName, data: nil)
        XCTAssertTrue(table.candidates.isEmpty)

        // 2. the TXT record arrives in a later callback; the candidate appears.
        table.applyAddressTXT(name: metalioName, data: txt(["profile=pdsh-mcp-1"]))
        let candidate = try XCTUnwrap(table.candidates.first)
        XCTAssertEqual(candidate.name, metalioName)
        XCTAssertEqual(candidate.url.absoluteString, "https://metalio-d02cc6.local:8443/mcp")
        XCTAssertEqual(candidate.id, "\(metalioName)@metalio-d02cc6.local:8443")
    }

    func testModernBrowserTXTIsEnoughWhenAddressCameFirst() throws {
        var table = LANDiscoveryTable()
        table.resolve(name: metalioName, host: metalioHost, port: metalioPort)
        XCTAssertTrue(table.candidates.isEmpty)
        // The NetService record never arrives; the modern browser delivered it.
        table.applyBrowserTXT(name: metalioName, data: txt(["profile=pdsh-mcp-1"]))
        XCTAssertEqual(table.candidates.first?.url.host, "metalio-d02cc6.local")
    }

    func testTXTwireEncodingRoundTripsThroughCandidate() throws {
        let wire = try XCTUnwrap(LANTextRecord.wire(["profile": "pdsh-mcp-1", "fw": "1.2.3"]))
        let candidate = try XCTUnwrap(LANDeviceCandidate(service: metalioName, host: metalioHost,
                                                         port: metalioPort, txt: wire))
        XCTAssertEqual(candidate.url.absoluteString, "https://metalio-d02cc6.local:8443/mcp")
        XCTAssertNil(LANTextRecord.wire([:]))
        XCTAssertNil(LANTextRecord.wire(["profile": String(repeating: "x", count: 300)]))
    }

    func testStrictValidationIsNotLoosened() {
        var table = LANDiscoveryTable()
        // A different profile is never a candidate, whichever pass delivered it.
        table.resolve(name: "other", host: metalioHost, port: metalioPort)
        table.applyAddressTXT(name: "other", data: txt(["profile=pdsh-mcp-2"]))
        table.applyBrowserTXT(name: "other", data: txt(["profile=pdsh-mcp-2"]))
        XCTAssertTrue(table.candidates.isEmpty)

        // A record without `profile` is refused too.
        table.resolve(name: "noprofile", host: metalioHost, port: metalioPort)
        table.applyBrowserTXT(name: "noprofile", data: txt(["version=1"]))
        XCTAssertTrue(table.candidates.isEmpty)

        // So is a TXT record that is not length-prefixed at all.
        table.resolve(name: "garbage", host: metalioHost, port: metalioPort)
        table.applyBrowserTXT(name: "garbage", data: Data("profile=pdsh-mcp-1".utf8))
        XCTAssertTrue(table.candidates.isEmpty)

        // The hostname canon still applies to what the resolver reported.
        table.resolve(name: "numeric", host: "metalio.1.2.3.4", port: metalioPort)
        table.applyBrowserTXT(name: "numeric", data: txt(["profile=pdsh-mcp-1"]))
        XCTAssertTrue(table.candidates.isEmpty)

        // An unusable port is refused as well.
        table.resolve(name: "port", host: metalioHost, port: 0)
        table.applyBrowserTXT(name: "port", data: txt(["profile=pdsh-mcp-1"]))
        XCTAssertTrue(table.candidates.isEmpty)
    }

    func testRemovalDropsTheCandidate() {
        var table = LANDiscoveryTable()
        table.resolve(name: metalioName, host: metalioHost, port: metalioPort)
        table.applyBrowserTXT(name: metalioName, data: txt(["profile=pdsh-mcp-1"]))
        XCTAssertEqual(table.candidates.count, 1)
        table.remove(name: metalioName)
        XCTAssertTrue(table.candidates.isEmpty)
    }

    func testCandidatesAreOrderedByNameAndDeduplicatedByName() {
        var table = LANDiscoveryTable()
        for (name, host) in [("metalio-b", "metalio-0b.local."), ("metalio-a", "metalio-0a.local.")] {
            table.resolve(name: name, host: host, port: metalioPort)
            table.applyAddressTXT(name: name, data: txt(["profile=pdsh-mcp-1"]))
        }
        XCTAssertEqual(table.candidates.map(\.name), ["metalio-a", "metalio-b"])
        // A second TXT update replaces the record instead of adding a candidate.
        table.applyAddressTXT(name: "metalio-a", data: txt(["profile=pdsh-mcp-1", "fw=2"]))
        XCTAssertEqual(table.candidates.count, 2)
    }
}
