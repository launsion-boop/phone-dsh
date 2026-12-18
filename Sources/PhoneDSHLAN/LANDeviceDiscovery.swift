// SPDX-License-Identifier: MIT
import Foundation
import Network
import Observation
import dnssd

// lan-mcp.md discovery: one `_pdsh-mcp._tcp` service is advertised as an address
// (host + port) and a TXT record (`profile=pdsh-mcp-1`). The two do not arrive
// together.
//
// `NetService` publishes them through different callbacks and in no fixed order:
// `netServiceDidResolveAddress` can fire **before** the TXT record exists, and
// `txtRecordData()` then answers `nil`. An earlier implementation read both in
// `netServiceDidResolveAddress` only, so a device whose TXT record arrived one
// callback later was dropped silently — Metalio E-Ink 4 Plus on iOS 27 published
// `metalio-d02cc6.local.:8443` and `profile=pdsh-mcp-1`, and never appeared.
//
// Three rules, all here:
//  1. keep the parts of a service in `LANDiscoveryRecord` and re-evaluate on
//     every arrival, with `startMonitoring()` plus `netService(_:didUpdateTXTRecord:)`
//     so a late TXT record emits the candidate immediately;
//  2. browse the same type with the modern `NWBrowser` (`.bonjourWithTXTRecord`),
//     which delivers the TXT record with the service itself, and resolve every
//     result with `DNSServiceResolve` — the C API answers host, port and TXT in
//     one atomic reply, where `NetService.resolve(withTimeout:)` on iOS 27 never
//     called back for the Metalio unit at all;
//  3. keep `NetServiceBrowser` as a **non-destructive** fallback: its failures
//     may never delete what the modern pass already established.
//
// Validation is unchanged: a candidate is only ever built by
// `LANDeviceCandidate`, which rejects a non-`pdsh-mcp-1` profile, a non-RFC-1123
// hostname and an unusable port.

/// The known parts of one `_pdsh-mcp._tcp` service, from either browsing pass.
struct LANDiscoveryRecord: Equatable {
    let service: String
    var host: String?
    var port: Int?
    /// `NetService.txtRecordData()` — `nil` until the record exists, and `nil`
    /// again when the service publishes no TXT record at all.
    var addressTXT: Data?
    /// The record the modern browser delivered with the service.
    var browserTXT: Data?

    init(service: String) { self.service = service }

    /// A candidate only when the address **and** a strictly valid TXT record are
    /// both known. The record is always built through `LANDeviceCandidate`; this
    /// type never loosens a rule, it only decides when enough is known to ask.
    var candidate: LANDeviceCandidate? {
        guard let host, let port else { return nil }
        for txt in [addressTXT, browserTXT] {
            guard let txt,
                  let candidate = LANDeviceCandidate(service: service, host: host, port: port, txt: txt)
            else { continue }
            return candidate
        }
        return nil
    }

    /// Whether anything usable is known yet. A resolve failure for a service in
    /// this state is the only case that may drop the entry.
    var hasAddressOrBrowserTXT: Bool { host != nil || browserTXT != nil }
}

/// The parts of every discovered service, keyed by service instance name (one
/// service type is browsed, so a name is unique on the link).
struct LANDiscoveryTable: Equatable {
    private(set) var records: [String: LANDiscoveryRecord] = [:]

    private mutating func take(_ name: String) -> LANDiscoveryRecord {
        if let existing = records[name] { return existing }
        let created = LANDiscoveryRecord(service: name)
        records[name] = created
        return created
    }

    mutating func resolve(name: String, host: String?, port: Int?) {
        var record = take(name)
        record.host = host
        record.port = port
        records[name] = record
    }

    mutating func applyAddressTXT(name: String, data: Data?) {
        var record = take(name)
        record.addressTXT = data
        records[name] = record
    }

    mutating func applyBrowserTXT(name: String, data: Data?) {
        var record = take(name)
        record.browserTXT = data
        records[name] = record
    }

    mutating func remove(name: String) { records.removeValue(forKey: name) }

    /// Drops a service only while nothing usable is known about it. Both passes
    /// resolve the same names, so one pass failing must not erase an address or
    /// a TXT record the other pass already delivered.
    mutating func dropIfUnresolved(name: String) {
        guard let record = records[name], !record.hasAddressOrBrowserTXT else { return }
        records.removeValue(forKey: name)
    }

    func record(named name: String) -> LANDiscoveryRecord? { records[name] }

    var count: Int { records.count }

    /// Newest set of candidates, by name, in the order the pages list them.
    var candidates: [LANDeviceCandidate] {
        records.values.compactMap(\.candidate).sorted {
            $0.name.localizedCaseInsensitiveCompare($1.name) == .orderedAscending
        }
    }
}

enum LANTextRecord {
    /// `NWTXTRecord` exposes its entries as a dictionary, while
    /// `LANDeviceCandidate` parses the DNS-SD wire form (length-prefixed
    /// `key=value` entries), so the entries are re-encoded here. DNS-SD's own
    /// 255-byte entry limit applies; an empty record stays `nil`.
    static func wire(_ entries: [String: String]) -> Data? {
        guard !entries.isEmpty else { return nil }
        var data = Data()
        for key in entries.keys.sorted() {
            guard let value = entries[key] else { continue }
            let entry = Array("\(key)=\(value)".utf8)
            guard !entry.isEmpty, entry.count <= 255 else { continue }
            data.append(UInt8(entry.count))
            data.append(contentsOf: entry)
        }
        return data.isEmpty ? nil : data
    }
}

/// The two conversions `DNSServiceResolve`'s C reply needs, kept in one place so
/// the byte order of the port is stated (and unit-tested) instead of implied.
enum LANServiceResolve {
    /// `DNSServiceResolve` reports the port in **network** byte order.
    static func port(_ networkOrder: UInt16) -> Int { Int(UInt16(bigEndian: networkOrder)) }

    static func host(_ cString: UnsafePointer<CChar>?) -> String {
        guard let cString else { return "" }
        return String(cString: cString)
    }

    /// Why `LANDeviceCandidate` refused a resolved service, in the order of its
    /// own `guard`s, so a diagnostic names the failing part instead of saying
    /// "invalid". Empty when the record is a valid candidate.
    static func rejection(service: String, host: String, port: Int, txt: Data) -> String {
        if LANDeviceCandidate(service: service, host: host, port: port, txt: txt) != nil { return "" }
        if !(1...63).contains(service.utf8.count) { return "service_length" }
        if !(1...65535).contains(port) { return "port" }
        if LANDeviceCandidate.hostname(host) == nil { return "hostname" }
        return "profile"
    }
}

/// Everything a `DNSServiceResolve` reply needs, kept out of the class so the C
/// callback can hop back to the main actor with a weak owner.
private final class LANResolveContext {
    let name: String
    weak var owner: LANDeviceDiscovery?

    init(name: String, owner: LANDeviceDiscovery) {
        self.name = name
        self.owner = owner
    }
}

/// `DNSServiceResolveReply`: cannot capture, so it reads its context and hops to
/// the main actor with plain values only.
private func lanResolveReply(
    _ sdRef: DNSServiceRef?,
    _ flags: DNSServiceFlags,
    _ interfaceIndex: UInt32,
    _ errorCode: DNSServiceErrorType,
    _ fullname: UnsafePointer<CChar>?,
    _ hosttarget: UnsafePointer<CChar>?,
    _ port: UInt16,
    _ txtLen: UInt16,
    _ txtRecord: UnsafePointer<UInt8>?,
    _ context: UnsafeMutableRawPointer?
) {
    guard let context else { return }
    let box = Unmanaged<LANResolveContext>.fromOpaque(context).takeUnretainedValue()
    let name = box.name
    let owner = box.owner
    guard errorCode == kDNSServiceErr_NoError else {
        let code = Int32(errorCode)
        Task { @MainActor in
            owner?.noteResolveFailure(name: name, source: "dnssd", detail: "error \(code)")
        }
        return
    }
    let host = LANServiceResolve.host(hosttarget)
    let resolvedPort = LANServiceResolve.port(port)
    var txt = Data()
    if let txtRecord, txtLen > 0 { txt = Data(bytes: txtRecord, count: Int(txtLen)) }
    guard !host.isEmpty, resolvedPort > 0 else {
        Task { @MainActor in
            owner?.noteResolveFailure(name: name, source: "dnssd", detail: "empty reply")
        }
        return
    }
    Task { @MainActor in
        owner?.noteResolved(name: name, host: host, port: resolvedPort, txt: txt)
    }
}

/// One in-flight `DNSServiceResolve`, owning its `DNSServiceRef` **and** its
/// callback context. Dropping the last reference deallocates both on the
/// resolver's own serial queue, so `stop()` can never leave a dangling ref or a
/// reply arriving into a torn-down discovery.
final class LANServiceResolver: @unchecked Sendable {
    let key: String
    let name: String
    private let queue: DispatchQueue
    private var ref: DNSServiceRef?
    private var context: UnsafeMutableRawPointer?

    private init(key: String, name: String, queue: DispatchQueue,
                 ref: DNSServiceRef, context: UnsafeMutableRawPointer) {
        self.key = key
        self.name = name
        self.queue = queue
        self.ref = ref
        self.context = context
    }

    static func start(name: String, type: String, domain: String, interfaceIndex: UInt32,
                      owner: LANDeviceDiscovery) -> LANServiceResolver? {
        let queue = DispatchQueue(label: "phone-dsh.lan.resolve", qos: .userInitiated)
        let box = LANResolveContext(name: name, owner: owner)
        let context = Unmanaged.passRetained(box).toOpaque()
        var ref: DNSServiceRef?
        let error = DNSServiceResolve(&ref, 0, interfaceIndex, name, type, domain,
                                      lanResolveReply, context)
        guard error == kDNSServiceErr_NoError, let ref else {
            Unmanaged<LANResolveContext>.fromOpaque(context).release()
            return nil
        }
        guard DNSServiceSetDispatchQueue(ref, queue) == kDNSServiceErr_NoError else {
            DNSServiceRefDeallocate(ref)
            Unmanaged<LANResolveContext>.fromOpaque(context).release()
            return nil
        }
        return LANServiceResolver(key: "\(name)@\(interfaceIndex)", name: name,
                                  queue: queue, ref: ref, context: context)
    }

    func invalidate() {
        guard let ref else { return }
        self.ref = nil
        let context = self.context
        self.context = nil
        queue.async {
            // A nil queue cancels the dispatch association and waits for an
            // in-flight reply, so the deallocation cannot race one.
            _ = DNSServiceSetDispatchQueue(ref, nil)
            DNSServiceRefDeallocate(ref)
            if let context { Unmanaged<LANResolveContext>.fromOpaque(context).release() }
        }
    }
}

/// Foreground-only discovery. Candidates are untrusted until a user grants an MCP endpoint.
@MainActor @Observable public final class LANDeviceDiscovery: NSObject, @preconcurrency NetServiceBrowserDelegate, @preconcurrency NetServiceDelegate {
    public private(set) var candidates: [LANDeviceCandidate] = []
    /// Internal setter: the resolve tests drive the reply handlers without
    /// starting a browse on the test machine's link.
    public internal(set) var scanning = false
    public private(set) var status = "点击扫描局域网设备"
    /// `kDNSServiceErr_PolicyDenied` (`-65570`) from the modern browser: the
    /// person has not allowed local network access for this app.
    public private(set) var permissionDenied = false
    /// One line the UI can show verbatim, e.g. `ready · 原始服务 1` or
    /// `waiting(-65570)`.
    public private(set) var diagnosticSummary = ""

    /// DEBUG telemetry sink, installed by the app at launch (one line in
    /// `PhoneDSHProbeApp`). `nil` — the only state a Release build can reach —
    /// makes every emission a no-op, and `emit` compiles its body out entirely
    /// under `!DEBUG`, so no field ever leaves the process in Release.
    public static var debugEventSink: (@Sendable (_ event: String, _ fields: [String: String]) -> Void)?

    @ObservationIgnored private var browser: NetServiceBrowser?
    internal var activeLegacyBrowserForTest: NetServiceBrowser? { browser }
    @ObservationIgnored private var modernBrowser: NWBrowser?
    @ObservationIgnored private var services: [String: NetService] = [:]
    /// One `DNSServiceResolve` per `name@interface`; removed on its reply or on `stop()`.
    @ObservationIgnored private var resolvers: [String: LANServiceResolver] = [:]
    /// Internal so the discovery tests can drive the merge/resolver rules without
    /// starting a real browse on the link.
    @ObservationIgnored var table = LANDiscoveryTable()
    @ObservationIgnored private var scanTask: Task<Void, Never>?
    @ObservationIgnored private var expiryTask: Task<Void, Never>?
    @ObservationIgnored private var browserState = "idle"
    /// The last state seen before `stopped` overwrote the summary, kept so a
    /// finished scan can still name how far it got.
    @ObservationIgnored private var lastReportedBrowserState = "idle"
    @ObservationIgnored private var rawServiceCount = 0

    static let serviceType = "_pdsh-mcp._tcp"
    static let serviceDomain = "local."
    static let maximumServices = 100
    /// `kDNSServiceErr_PolicyDenied` from `<dns_sd.h>`.
    static let policyDeniedCode = Int32(kDNSServiceErr_PolicyDenied)

    public override init() { super.init() }

    /// `keepingResults`: a background re-scan keeps what is listed, so rows
    /// don't blink out while the browse runs again.
    /// `autoStopAfter`: defaults to 15s for one-shot scans (e.g. MCP settings);
    /// pass `nil` on foreground-only device pages that stop explicitly in `onDisappear`
    /// so the browse stays alive without flashing "未发现设备 / stopped" mid-scan.
    public func start(keepingResults: Bool = false, autoStopAfter: Duration? = .seconds(15)) {
        let _ = teardownBrowsers()
        expiryTask?.cancel(); expiryTask = nil
        if !keepingResults { table = LANDiscoveryTable() }
        permissionDenied = false
        rawServiceCount = 0
        publish()
        let browser = NetServiceBrowser()
        browser.delegate = self
        // A SwiftUI `List` scrolls in the main run loop's tracking mode; a browse
        // scheduled for `.default` only is starved for the whole scroll.
        browser.schedule(in: .main, forMode: .common)
        self.browser = browser
        scanning = true
        status = "正在扫描局域网设备"
        noteBrowserState("browsing")
        emit("lan.scan.start", ["service_type": Self.serviceType, "domain": Self.serviceDomain])
        browser.searchForServices(ofType: "\(Self.serviceType).", inDomain: Self.serviceDomain)
        startModernBrowser()
        if let autoStopAfter {
            scanTask = Task { [weak self] in
                try? await Task.sleep(for: autoStopAfter)
                guard !Task.isCancelled, let self else { return }
                self.stop()
            }
            expiryTask = Task { [weak self] in
                try? await Task.sleep(for: .seconds(120))
                guard !Task.isCancelled, let self else { return }
                self.table = LANDiscoveryTable()
                self.publish()
                self.status = "扫描结果已过期，请重新扫描"
            }
        }
    }

    /// Cancels active browsers and resolvers without mutating `scanning`, `status`,
    /// or `browserState`, so a seamless refresh never flashes `stopped` / `未发现设备`.
    private func teardownBrowsers() -> Bool {
        scanTask?.cancel(); scanTask = nil
        browser?.delegate = nil
        browser?.stop(); browser = nil
        modernBrowser?.stateUpdateHandler = nil
        modernBrowser?.browseResultsChangedHandler = nil
        modernBrowser?.cancel(); modernBrowser = nil
        for service in services.values {
            service.delegate = nil
            service.stopMonitoring()
            service.stop()
            service.remove(from: .main, forMode: .common)
        }
        services.removeAll()
        let hadResolvers = !resolvers.isEmpty
        for resolver in resolvers.values { resolver.invalidate() }
        resolvers.removeAll()
        return hadResolvers
    }

    public func stop() {
        let hadResolvers = teardownBrowsers()
        let wasScanning = scanning
        scanning = false
        if !permissionDenied {
            status = candidates.isEmpty ? "未发现设备，可重新扫描或手动添加" : "选择设备并确认地址与凭证"
        }
        noteBrowserState("stopped")
        if wasScanning || hadResolvers {
            emit("lan.scan.stop", ["candidates": String(candidates.count)])
        }
    }

    public func clear() {
        stop(); expiryTask?.cancel(); expiryTask = nil
        table = LANDiscoveryTable()
        candidates = []
    }

    // MARK: - Diagnostics

    /// Internal so the discovery tests can drive the browser states the modern
    /// pass would report without starting a browse on the test machine's link.
    func noteBrowserState(_ state: String) {
        browserState = state
        // Everything but our own `stopped` marker is remembered, so a scan that
        // never got past `browsing` still says so instead of vanishing.
        if state != "stopped" { lastReportedBrowserState = state }
        refreshDiagnosticSummary()
    }

    /// `stopped` says the scan ended, not whether it ever ran: the UI's
    /// `stopped · 原始服务 0` line was printed both for "this link has no
    /// `_pdsh-mcp._tcp` service" and for "the browse never left setup", and the
    /// two need opposite fixes. The state the browser actually reported is kept
    /// next to it, so the same line reads `stopped(ready) · 原始服务 0` or
    /// `stopped(waiting(-65570)) · 原始服务 0`.
    private var summaryState: String {
        guard browserState == "stopped", lastReportedBrowserState != "idle" else {
            return browserState
        }
        return "stopped(\(lastReportedBrowserState))"
    }

    private func refreshDiagnosticSummary() {
        diagnosticSummary = "\(summaryState) · 原始服务 \(rawServiceCount)"
    }

    /// DEBUG-only emission. The body — sink lookup included — is compiled out
    /// under `!DEBUG`, so Release records, formats and sends nothing.
    private func emit(_ event: String, _ fields: [String: String] = [:]) {
        #if DEBUG
        Self.debugEventSink?(event, fields)
        #endif
    }

    /// Publishes the merged set; a late TXT record therefore appears in the UI at
    /// the callback that delivered it, not at the next scan.
    private func publish() {
        let next = table.candidates
        if next != candidates { candidates = next }
        refreshDiagnosticSummary()
    }

    // MARK: - Modern pass (TXT with the service, atomic resolve)

    /// `.bonjourWithTXTRecord` delivers the TXT record together with the service,
    /// and `DNSServiceResolve` then answers the address for that exact result.
    private func startModernBrowser() {
        let parameters = NWParameters()
        parameters.includePeerToPeer = false
        let browser = NWBrowser(for: .bonjourWithTXTRecord(type: Self.serviceType, domain: Self.serviceDomain),
                                using: parameters)
        browser.stateUpdateHandler = { [weak self] state in
            switch state {
            case .ready:
                Task { @MainActor [weak self] in self?.noteBrowserReady() }
            case .waiting(let error):
                Task { @MainActor [weak self] in self?.noteBrowserWaiting(error) }
            case .failed(let error):
                Task { @MainActor [weak self] in self?.noteBrowserFailed(error) }
            default:
                // `.setup` / `.cancelled` carry no error but they say whether the
                // browse ever left setup at all, which is the difference between
                // "no services" and "never browsed".
                let name = Self.stateName(state)
                Task { @MainActor [weak self] in
                    self?.emit("lan.browser.state", ["state": name])
                }
            }
        }
        browser.browseResultsChangedHandler = { [weak self] results, _ in
            var known: [(name: String, type: String, domain: String, interfaceIndex: UInt32,
                         interfaceName: String, txt: Data?)] = []
            for result in results {
                guard case let .service(name, type, domain, interface) = result.endpoint else { continue }
                var txt: Data?
                if case let .bonjour(record) = result.metadata {
                    txt = LANTextRecord.wire(record.dictionary)
                }
                known.append((
                    name: name, type: type, domain: domain,
                    interfaceIndex: UInt32(interface?.index ?? 0),
                    interfaceName: interface?.name ?? "-",
                    txt: txt
                ))
            }
            Task { @MainActor [weak self] in self?.noteBrowserResults(known) }
        }
        browser.start(queue: .main)
        modernBrowser = browser
    }

    private func noteBrowserReady() {
        guard scanning else { return }
        permissionDenied = false
        noteBrowserState("ready")
        emit("lan.browser.state", ["state": "ready", "summary": diagnosticSummary])
    }

    /// The `NWBrowser.State` case name; `nonisolated` because the browser's
    /// state handler formats it off the main actor.
    nonisolated static func stateName(_ state: NWBrowser.State) -> String {
        switch state {
        case .setup: return "setup"
        case .ready: return "ready"
        case .waiting: return "waiting"
        case .failed: return "failed"
        case .cancelled: return "cancelled"
        @unknown default: return "unknown"
        }
    }

    internal func noteBrowserWaiting(_ error: NWError) {
        guard scanning else { return }
        var code = ""
        var denied = false
        if case let .dns(dnsCode) = error {
            code = "\(dnsCode)"
            denied = dnsCode == Self.policyDeniedCode
        }
        permissionDenied = denied
        noteBrowserState(code.isEmpty ? "waiting" : "waiting(\(code))")
        if denied {
            status = "未开启本地网络权限，请在系统设置中允许本地网络"
        } else {
            status = "局域网浏览器等待中：\(error.localizedDescription)"
        }
        emit("lan.browser.state", [
            "state": "waiting",
            "error": error.localizedDescription,
            "code": code,
            "permission_denied": denied ? "true" : "false",
        ])
        if denied {
            let _ = teardownBrowsers()
            scanning = false
        }
    }

    private func noteBrowserFailed(_ error: NWError) {
        var code = ""
        if case let .dns(dnsCode) = error { code = "\(dnsCode)" }
        noteBrowserState(code.isEmpty ? "failed" : "failed(\(code))")
        emit("lan.browser.state", ["state": "failed", "error": error.localizedDescription, "code": code])
        modernBrowserFailed()
    }

    private func noteBrowserResults(_ known: [(name: String, type: String, domain: String,
                                               interfaceIndex: UInt32, interfaceName: String, txt: Data?)]) {
        guard scanning else { return }
        for item in known {
            if table.record(named: item.name) == nil { rawServiceCount += 1 }
            table.applyBrowserTXT(name: item.name, data: item.txt)
            emit("lan.service.found", [
                "source": "nw",
                "name": item.name,
                "has_txt": item.txt == nil ? "false" : "true",
                "interface": item.interfaceName,
                "interface_index": String(item.interfaceIndex),
            ])
            // The deprecated browser may already have resolved the address; the
            // C resolver is started per NW result regardless, because its reply
            // also carries the TXT record atomically.
            resolveModern(name: item.name, type: item.type, domain: item.domain,
                          interfaceIndex: item.interfaceIndex)
        }
        // Emitted even when nothing was found: "the browser reported 0 results"
        // and "the browser never reported" are different failures, and the UI's
        // `stopped · 原始服务 0` line cannot tell them apart.
        emit("lan.browser.results", [
            "results": String(known.count),
            "raw_service_count": String(rawServiceCount),
        ])
        publish()
    }

    private func modernBrowserFailed() {
        // The deprecated browser is still running; only its TXT records are lost.
        modernBrowser?.stateUpdateHandler = nil
        modernBrowser?.browseResultsChangedHandler = nil
        modernBrowser?.cancel(); modernBrowser = nil
    }

    private func resolveModern(name: String, type: String, domain: String, interfaceIndex: UInt32) {
        let key = "\(name)@\(interfaceIndex)"
        guard resolvers[key] == nil, resolvers.count < Self.maximumServices else { return }
        guard let resolver = LANServiceResolver.start(name: name, type: type, domain: domain,
                                                     interfaceIndex: interfaceIndex, owner: self) else {
            emit("lan.resolve.fail", ["source": "dnssd", "name": name, "error": "start"])
            return
        }
        resolvers[key] = resolver
    }

    /// A `DNSServiceResolve` reply: host, port and TXT in one callback.
    func noteResolved(name: String, host: String, port: Int, txt: Data) {
        dropResolvers(for: name)
        guard scanning else { return }
        table.resolve(name: name, host: host, port: port)
        if !txt.isEmpty { table.applyAddressTXT(name: name, data: txt) }
        publish()
        let known = table.record(named: name)
        let txtForCheck: Data = {
            if !txt.isEmpty { return txt }
            return known?.browserTXT ?? known?.addressTXT ?? Data()
        }()
        let rejection = LANServiceResolve.rejection(service: name, host: host, port: port, txt: txtForCheck)
        emit("lan.resolve.ok", [
            "source": "dnssd",
            "name": name,
            "host": host,
            "port": String(port),
            "txt_bytes": String(txt.count),
            "candidate_valid": rejection.isEmpty ? "true" : "false",
            "invalid_because": rejection,
        ])
    }

    /// A resolve attempt from either pass failed. The entry is dropped only when
    /// nothing usable is known about it yet, so a `NetService` timeout can never
    /// erase an address or TXT record the modern pass delivered.
    func noteResolveFailure(name: String, source: String, detail: String) {
        dropResolvers(for: name)
        table.dropIfUnresolved(name: name)
        publish()
        emit("lan.resolve.fail", ["source": source, "name": name, "error": detail])
    }

    private func dropResolvers(for name: String) {
        for (key, resolver) in resolvers where resolver.name == name {
            resolver.invalidate()
            resolvers.removeValue(forKey: key)
        }
    }

    // MARK: - Deprecated pass (non-destructive fallback)

    private func resolve(name: String) {
        guard services[name] == nil else { return }
        let service = NetService(domain: Self.serviceDomain, type: "\(Self.serviceType).", name: name)
        service.delegate = self
        service.schedule(in: .main, forMode: .common)
        services[name] = service
        service.resolve(withTimeout: 5)
    }

    private func remove(name: String) {
        if let service = services.removeValue(forKey: name) {
            service.delegate = nil
            service.stopMonitoring()
            service.stop()
            service.remove(from: .main, forMode: .common)
        }
        table.remove(name: name)
        publish()
    }

    // MARK: - NetServiceBrowserDelegate

    public func netServiceBrowser(_ browser: NetServiceBrowser, didFind service: NetService, moreComing: Bool) {
        guard self.browser === browser, services.count < Self.maximumServices else { return }
        let name = service.name
        // One resolver per service name: the modern pass may already have started it.
        guard services[name] == nil else { return }
        service.delegate = self
        service.schedule(in: .main, forMode: .common)
        services[name] = service
        if table.record(named: name) == nil { rawServiceCount += 1 }
        table.applyAddressTXT(name: name, data: service.txtRecordData())
        resolve(name: name)
        publish()
    }

    public func netServiceBrowser(_ browser: NetServiceBrowser, didRemove service: NetService, moreComing: Bool) {
        guard self.browser === browser else { return }
        remove(name: service.name)
    }

    public func netServiceBrowser(_ browser: NetServiceBrowser, didNotSearch errorDict: [String: NSNumber]) {
        guard self.browser === browser else { return }
        // `NetServiceBrowser` reports why it never started browsing here and
        // nowhere else; the replacement status line says "permission" for every
        // code, so the codes themselves have to be recorded to tell a missing
        // entitlement (`-65570`) from a busy/misconfigured browse (`-72000`…).
        let detail = errorDict
            .map { "\($0.key)=\($0.value.stringValue)" }
            .sorted()
            .joined(separator: ",")
        emit("lan.browser.did_not_search", [
            "browser": "netservice",
            "error": detail,
            "codes": errorDict[NetService.errorCode]?.stringValue ?? "",
            "domain": errorDict[NetService.errorDomain]?.stringValue ?? "",
        ])
        // Rule 3: `NetServiceBrowser` is a non-destructive fallback. When the
        // modern `NWBrowser` pass is active, retire only the failed fallback
        // instead of aborting the whole scan mid-flight.
        self.browser?.delegate = nil
        self.browser?.stop()
        self.browser = nil
        guard modernBrowser == nil else { return }
        stop(); status = "局域网扫描失败，请检查本地网络权限"
    }

    // MARK: - NetServiceDelegate

    public func netServiceDidResolveAddress(_ sender: NetService) {
        let name = sender.name
        guard services[name] === sender else { return }
        table.resolve(name: name, host: sender.hostName, port: sender.port)
        table.applyAddressTXT(name: name, data: sender.txtRecordData())
        // TXT records that arrive after the address are delivered as updates.
        sender.startMonitoring()
        publish()
    }

    public func netService(_ sender: NetService, didUpdateTXTRecord data: Data) {
        let name = sender.name
        guard services[name] === sender else { return }
        table.applyAddressTXT(name: name, data: data)
        publish()
    }

    public func netService(_ sender: NetService, didNotResolve errorDict: [String: NSNumber]) {
        let name = sender.name
        if let service = services[name], service === sender {
            services.removeValue(forKey: name)
            service.delegate = nil
            service.stop()
            service.remove(from: .main, forMode: .common)
        }
        let code = errorDict[NetService.errorCode]?.stringValue ?? ""
        noteResolveFailure(name: name, source: "netservice",
                           detail: code.isEmpty ? "didNotResolve" : "error \(code)")
    }
}
