// SPDX-License-Identifier: MIT
import Foundation
import Network
import Observation

// lan-mcp.md discovery: one `_pdsh-mcp._tcp` service is advertised as an address
// (host + port) and a TXT record (`profile=pdsh-mcp-1`). The two do not arrive
// together.
//
// `NetService` publishes them through different callbacks and in no fixed order:
// `netServiceDidResolveAddress` can fire **before** the TXT record exists, and
// `txtRecordData()` then answers `nil`. The previous implementation read both in
// `netServiceDidResolveAddress` only, so a device whose TXT record arrived one
// callback later was dropped silently — Metalio E-Ink 4 Plus on iOS 27 published
// `metalio-d02cc6.local.:8443` and `profile=pdsh-mcp-1`, and never appeared.
//
// Two fixes, both here:
//  1. keep the parts of a service in `LANDiscoveryRecord` and re-evaluate on
//     every arrival, with `startMonitoring()` plus `netService(_:didUpdateTXTRecord:)`
//     so a late TXT record emits the candidate immediately;
//  2. browse the same type with the modern `NWBrowser` (`.bonjourWithTXTRecord`),
//     which delivers the TXT record with the service itself, and resolve any
//     service it knows through `NetService(domain:type:name:)`.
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

/// Foreground-only discovery. Candidates are untrusted until a user grants an MCP endpoint.
@MainActor @Observable public final class LANDeviceDiscovery: NSObject, @preconcurrency NetServiceBrowserDelegate, @preconcurrency NetServiceDelegate {
    public private(set) var candidates: [LANDeviceCandidate] = []
    public private(set) var scanning = false
    public private(set) var status = "点击扫描局域网设备"
    @ObservationIgnored private var browser: NetServiceBrowser?
    @ObservationIgnored private var modernBrowser: NWBrowser?
    @ObservationIgnored private var services: [String: NetService] = [:]
    @ObservationIgnored private var table = LANDiscoveryTable()
    @ObservationIgnored private var scanTask: Task<Void, Never>?
    @ObservationIgnored private var expiryTask: Task<Void, Never>?

    static let serviceType = "_pdsh-mcp._tcp"
    static let serviceDomain = "local."
    static let maximumServices = 100

    public override init() { super.init() }

    public func start() {
        stop()
        expiryTask?.cancel(); expiryTask = nil
        table = LANDiscoveryTable()
        publish()
        let browser = NetServiceBrowser()
        browser.delegate = self
        self.browser = browser
        scanning = true
        status = "正在扫描局域网设备"
        browser.searchForServices(ofType: "\(Self.serviceType).", inDomain: Self.serviceDomain)
        startModernBrowser()
        scanTask = Task { [weak self] in
            try? await Task.sleep(for: .seconds(15))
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

    public func stop() {
        scanTask?.cancel(); scanTask = nil
        browser?.delegate = nil
        browser?.stop(); browser = nil
        modernBrowser?.cancel(); modernBrowser = nil
        for service in services.values {
            service.delegate = nil
            service.stopMonitoring()
            service.stop()
        }
        services.removeAll()
        scanning = false
        status = candidates.isEmpty ? "未发现设备，可重新扫描或手动添加" : "选择设备并确认地址与凭证"
    }

    public func clear() {
        stop(); expiryTask?.cancel(); expiryTask = nil
        table = LANDiscoveryTable()
        candidates = []
    }

    /// Publishes the merged set; a late TXT record therefore appears in the UI at
    /// the callback that delivered it, not at the next scan.
    private func publish() {
        let next = table.candidates
        if next != candidates { candidates = next }
    }

    // MARK: - Modern pass (TXT with the service)

    /// `.bonjourWithTXTRecord` delivers the TXT record together with the service,
    /// so the profile is known even when the deprecated resolver never delivers
    /// it. Host and port still need a resolver, which `NetService` provides.
    private func startModernBrowser() {
        let parameters = NWParameters()
        parameters.includePeerToPeer = false
        let browser = NWBrowser(for: .bonjourWithTXTRecord(type: Self.serviceType, domain: Self.serviceDomain),
                               using: parameters)
        browser.stateUpdateHandler = { [weak self] state in
            guard case .failed = state else { return }
            Task { @MainActor [weak self] in self?.modernBrowserFailed() }
        }
        browser.browseResultsChangedHandler = { [weak self] results, _ in
            var known: [(name: String, txt: Data?)] = []
            for result in results {
                guard case let .service(name, _, _, _) = result.endpoint else { continue }
                var txt: Data?
                if case let .bonjour(record) = result.metadata {
                    txt = LANTextRecord.wire(record.dictionary)
                }
                known.append((name, txt))
            }
            Task { @MainActor [weak self] in self?.noteBrowserResults(known) }
        }
        browser.start(queue: .main)
        modernBrowser = browser
    }

    private func noteBrowserResults(_ known: [(name: String, txt: Data?)]) {
        guard scanning else { return }
        for item in known {
            table.applyBrowserTXT(name: item.name, data: item.txt)
            // A service the deprecated browser missed is resolved here instead.
            if services[item.name] == nil, services.count < Self.maximumServices {
                resolve(name: item.name)
            }
        }
        publish()
    }

    private func modernBrowserFailed() {
        // The deprecated browser is still running; only its TXT records are lost.
        modernBrowser?.cancel(); modernBrowser = nil
    }

    private func resolve(name: String) {
        let service = NetService(domain: Self.serviceDomain, type: "\(Self.serviceType).", name: name)
        service.delegate = self
        services[name] = service
        service.resolve(withTimeout: 5)
    }

    private func remove(name: String) {
        services.removeValue(forKey: name)?.stop()
        table.remove(name: name)
        publish()
    }

    // MARK: - NetServiceBrowserDelegate

    public func netServiceBrowser(_ browser: NetServiceBrowser, didFind service: NetService, moreComing: Bool) {
        guard self.browser === browser, services.count < Self.maximumServices else { return }
        let name = service.name
        // One resolver per service name: the modern pass may already have started it.
        guard services[name] == nil else { return }
        services[name] = service
        service.delegate = self
        table.applyAddressTXT(name: name, data: service.txtRecordData())
        service.resolve(withTimeout: 5)
    }

    public func netServiceBrowser(_ browser: NetServiceBrowser, didRemove service: NetService, moreComing: Bool) {
        guard self.browser === browser else { return }
        remove(name: service.name)
    }

    public func netServiceBrowser(_ browser: NetServiceBrowser, didNotSearch errorDict: [String: NSNumber]) {
        guard self.browser === browser else { return }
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
        if services[name] === sender { services.removeValue(forKey: name) }
        table.remove(name: name)
        publish()
    }
}
