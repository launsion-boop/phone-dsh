// SPDX-License-Identifier: MIT
// lan-mcp.md discovery: a service's address and its TXT record arrive in
// separate callbacks, and on iOS 27 the TXT record of `Metalio E-Ink 4 Plus`
// arrived *after* `netServiceDidResolveAddress`, while `NetService` never
// resolved at all. These tests drive the merge with that order, the
// `DNSServiceResolve` reply conversions (network byte order), the
// non-destructive fallback failure, plus the strict validation that must stay
// intact.

import Foundation
import Network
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

        // An A-label is excluded by the same canon step.
        table.resolve(name: "alabel", host: "xn--metalio-0.local.", port: metalioPort)
        table.applyBrowserTXT(name: "alabel", data: txt(["profile=pdsh-mcp-1"]))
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

/// `DNSServiceResolve` reply handling: the port is in network byte order, and a
/// failure from the deprecated pass may not delete what the modern pass knows.
final class LANDeviceDiscoveryResolveTests: XCTestCase {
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

    /// 8443 == 0x20FB; the wire bytes are `20 FB`, which a little-endian `UInt16`
    /// load reports as 0xFB20. `DNSServiceResolve` hands over that raw value.
    func testResolvePortIsNetworkByteOrder() {
        XCTAssertEqual(LANServiceResolve.port(0xFB20), 8443)
        // The reply value is the raw network-order load; feeding the host-order
        // constant back in must therefore be the reverse conversion.
        XCTAssertEqual(LANServiceResolve.port(UInt16(8443).bigEndian), 8443)
    }

    func testResolveHostIgnoresMissingCString() {
        XCTAssertEqual(LANServiceResolve.host(nil), "")
        "metalio-d02cc6.local.".withCString { XCTAssertEqual(LANServiceResolve.host($0), "metalio-d02cc6.local.") }
    }

    func testRejectionNamesTheFailingPart() {
        let good = txt(["profile=pdsh-mcp-1"])
        XCTAssertEqual(LANServiceResolve.rejection(
            service: metalioName, host: metalioHost, port: metalioPort, txt: good), "")
        XCTAssertEqual(LANServiceResolve.rejection(
            service: metalioName, host: "metalio.1.2.3.4", port: metalioPort, txt: good), "hostname")
        XCTAssertEqual(LANServiceResolve.rejection(
            service: metalioName, host: metalioHost, port: 0, txt: good), "port")
        XCTAssertEqual(LANServiceResolve.rejection(
            service: metalioName, host: metalioHost, port: metalioPort,
            txt: txt(["profile=pdsh-mcp-2"])), "profile")
        XCTAssertEqual(LANServiceResolve.rejection(
            service: "", host: metalioHost, port: metalioPort, txt: good), "service_length")
    }

    @MainActor
    func testResolvedReplyMergesHostPortAndTXT() throws {
        let discovery = LANDeviceDiscovery()
        discovery.scanning = true
        // The modern browser delivered the TXT record first, without an address.
        discovery.table.applyBrowserTXT(name: metalioName, data: txt(["profile=pdsh-mcp-1"]))
        XCTAssertTrue(discovery.candidates.isEmpty)

        // The resolver reply supplies the address; the merge emits one candidate.
        discovery.noteResolved(name: metalioName, host: metalioHost, port: 8443,
                               txt: txt(["profile=pdsh-mcp-1"]))
        let candidate = try XCTUnwrap(discovery.candidates.first)
        XCTAssertEqual(candidate.url.absoluteString, "https://metalio-d02cc6.local:8443/mcp")
    }

    @MainActor
    func testResolveFailureKeepsAnAddressDeliveredByAnotherPass() {
        let discovery = LANDeviceDiscovery()
        discovery.scanning = true
        discovery.table.resolve(name: metalioName, host: metalioHost, port: metalioPort)
        discovery.table.applyBrowserTXT(name: metalioName, data: txt(["profile=pdsh-mcp-1"]))
        XCTAssertEqual(discovery.table.candidates.count, 1)

        // `netService(_:didNotResolve:)` on the deprecated pass must not wipe it.
        discovery.noteResolveFailure(name: metalioName, source: "netservice", detail: "error -72007")
        XCTAssertEqual(discovery.candidates.count, 1)
        XCTAssertEqual(discovery.candidates.first?.url.host, "metalio-d02cc6.local")
    }

    @MainActor
    func testResolveFailureDropsAnEntryWithNothingUsableYet() {
        let discovery = LANDeviceDiscovery()
        discovery.scanning = true
        discovery.table.resolve(name: metalioName, host: nil, port: nil)
        XCTAssertEqual(discovery.table.count, 1)
        // Nothing known: no address, no TXT record. Dropping it is safe.
        discovery.noteResolveFailure(name: metalioName, source: "dnssd", detail: "error -65568")
        XCTAssertEqual(discovery.table.count, 0)
        XCTAssertTrue(discovery.candidates.isEmpty)
    }

    @MainActor
    func testStopIsSafeWithNoScanRunning() {
        // `stop()` must not leave a resolver or a browse behind, and a second
        // call (the common case: a page disappearing after a rescan) is a no-op.
        let discovery = LANDeviceDiscovery()
        discovery.stop()
        discovery.stop()
        XCTAssertFalse(discovery.scanning)
        XCTAssertTrue(discovery.diagnosticSummary.hasPrefix("stopped"))
        XCTAssertFalse(discovery.permissionDenied)
    }

    @MainActor
    func testDebugSinkIsNilUntilTheAppInstallsIt() {
        // Release builds only ever see `nil`, which makes `emit` a no-op.
        XCTAssertNil(LANDeviceDiscovery.debugEventSink)
    }

    @MainActor
    func testFinishedScanKeepsTheStateThatExplainsAnEmptyResult() {
        // `stopped · 原始服务 0` used to be the only line the DEBUG UI printed —
        // for "this link has no _pdsh-mcp._tcp service" and for "the browse never
        // reached ready" alike, which need opposite fixes. The state the browser
        // actually reported now survives the stop.
        let reachedReady = LANDeviceDiscovery()
        reachedReady.noteBrowserState("ready")
        reachedReady.stop()
        XCTAssertEqual(reachedReady.diagnosticSummary, "stopped(ready) · 原始服务 0")

        let neverStarted = LANDeviceDiscovery()
        neverStarted.noteBrowserState("browsing")
        neverStarted.stop()
        XCTAssertEqual(neverStarted.diagnosticSummary, "stopped(browsing) · 原始服务 0")

        let denied = LANDeviceDiscovery()
        denied.noteBrowserState("waiting(-65570)")
        denied.stop()
        XCTAssertTrue(denied.diagnosticSummary.hasPrefix("stopped(waiting(-65570))"))
    }

    @MainActor
    func testStopBeforeAnyBrowseStillReadsAsStopped() {
        // A discovery that never started has no reported state to name.
        let discovery = LANDeviceDiscovery()
        discovery.stop()
        XCTAssertEqual(discovery.diagnosticSummary, "stopped · 原始服务 0")
    }

    @MainActor
    func testDeprecatedBrowserDidNotSearchKeepsModernBrowserScanning() {
        let discovery = LANDeviceDiscovery()
        discovery.start(keepingResults: false, autoStopAfter: nil)
        defer { discovery.stop() }
        let legacy = discovery.activeLegacyBrowserForTest
        XCTAssertNotNil(legacy)
        if let legacy {
            discovery.netServiceBrowser(legacy, didNotSearch: [
                NetService.errorCode: NSNumber(value: -72000),
                NetService.errorDomain: NSNumber(value: 10),
            ])
        }
        // Modern NWBrowser stays alive: scanning must not abort mid-flight.
        XCTAssertTrue(discovery.scanning)
        XCTAssertFalse(discovery.diagnosticSummary.hasPrefix("stopped"))
        XCTAssertNil(discovery.activeLegacyBrowserForTest)
    }

    @MainActor
    func testSeamlessRestartKeepingResultsDoesNotFlashStopped() {
        let discovery = LANDeviceDiscovery()
        discovery.start(keepingResults: false, autoStopAfter: nil)
        defer { discovery.stop() }
        discovery.noteResolved(name: metalioName, host: metalioHost, port: metalioPort,
                               txt: txt(["profile=pdsh-mcp-1"]))
        XCTAssertEqual(discovery.candidates.count, 1)

        discovery.start(keepingResults: true, autoStopAfter: nil)
        XCTAssertTrue(discovery.scanning)
        XCTAssertEqual(discovery.candidates.count, 1)
        XCTAssertEqual(discovery.status, "正在扫描局域网设备")
        XCTAssertFalse(discovery.diagnosticSummary.hasPrefix("stopped"))
    }

    @MainActor
    func testPolicyDeniedStopsScanningAndPreservesPermissionMessage() {
        let discovery = LANDeviceDiscovery()
        discovery.start(keepingResults: false, autoStopAfter: nil)
        defer { discovery.stop() }
        discovery.noteBrowserWaiting(.dns(LANDeviceDiscovery.policyDeniedCode))
        XCTAssertTrue(discovery.permissionDenied)
        XCTAssertFalse(discovery.scanning)
        XCTAssertTrue(discovery.status.contains("本地网络权限"))
    }
}
