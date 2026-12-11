// SPDX-License-Identifier: MIT
import Foundation
#if DEBUG
import Darwin
#endif

/// DEBUG-only local ADB telemetry ring buffer and opt-in fire-and-forget collector client.
/// Under Release (`!DEBUG`), recording is an immediate no-op with zero network activity.
/// In DEBUG builds, network delivery is disabled by default (`collectorOrigin()` returns `""`)
/// unless configured at runtime via `PDSH_TELEMETRY_URL`, `PDSH_TELEMETRY_ORIGIN`, or
/// `UserDefaults` (`phoneDSH.debug.telemetryOrigin` / `phoneDSH.debug.telemetryUrl`).
///
/// Every DEBUG event is **also** mirrored to `Documents/debug-telemetry.jsonl`, so a
/// device build can always be inspected over USB (`devicectl device copy from`)
/// even when the collector origin is wrong, out of reach, or dropped by ATS —
/// the exact case where the ring buffer alone leaves no trace at all. A failed
/// `POST /ingest` writes its `NSError` domain/code/description to that same file
/// (bounded to the first few failures per launch, so a dead collector cannot
/// grow the log without limit).
public enum ADBTelemetry {
    public static let defaultCollectorOrigin = ""
    private static let persistedOriginKey = "phoneDSH.debug.telemetryOrigin"
    /// The on-device mirror of every DEBUG event, next to the other DEBUG logs.
    public static let debugLogFileName = "debug-telemetry.jsonl"
    /// Rotated once at this size: `debug-telemetry.jsonl` → `debug-telemetry.1.jsonl`.
    public static let debugLogMaximumBytes = 2 * 1024 * 1024
    /// A dead collector must not append one line per event; five per launch is
    /// enough to name the failure, and every later failure is counted, not written.
    public static let debugLogMaximumPOSTFailures = 5

    public static func setCollectorOrigin(_ origin: String) {
        #if DEBUG
        let cleaned = stripTrailingSlash(origin.trimmingCharacters(in: .whitespacesAndNewlines))
        if cleaned.isEmpty {
            UserDefaults.standard.removeObject(forKey: persistedOriginKey)
            UserDefaults.standard.removeObject(forKey: "phoneDSH.debug.telemetryUrl")
        } else {
            UserDefaults.standard.set(cleaned, forKey: persistedOriginKey)
        }
        #endif
    }

    public static func collectorOrigin() -> String {
        #if DEBUG
        for envKey in ["PDSH_TELEMETRY_URL", "PDSH_TELEMETRY_ORIGIN"] {
            if let env = ProcessInfo.processInfo.environment[envKey]?
                .trimmingCharacters(in: .whitespacesAndNewlines),
               !env.isEmpty {
                let cleaned = stripTrailingSlash(env)
                persistIfUnset(cleaned)
                return cleaned
            }
        }
        for defaultsKey in [persistedOriginKey, "phoneDSH.debug.telemetryUrl"] {
            if let saved = UserDefaults.standard.string(forKey: defaultsKey)?
                .trimmingCharacters(in: .whitespacesAndNewlines),
               !saved.isEmpty {
                let cleaned = stripTrailingSlash(saved)
                persistIfUnset(cleaned)
                return cleaned
            }
        }
        if let plist = Bundle.main.object(forInfoDictionaryKey: "PDSHDebugCollectorOrigin") as? String {
            let trimmed = plist.trimmingCharacters(in: .whitespacesAndNewlines)
            if !trimmed.isEmpty && !trimmed.hasPrefix("$(") {
                return stripTrailingSlash(trimmed)
            }
        }
        return defaultCollectorOrigin
        #else
        return defaultCollectorOrigin
        #endif
    }

    #if DEBUG
    private static func persistIfUnset(_ cleaned: String) {
        guard ProcessInfo.processInfo.environment["XCTestConfigurationFilePath"] == nil else { return }
        guard let bundleID = Bundle.main.bundleIdentifier,
              !bundleID.isEmpty else { return }
        let persisted = UserDefaults.standard.persistentDomain(forName: bundleID)?[persistedOriginKey] as? String
        if persisted?.isEmpty ?? true {
            UserDefaults.standard.set(cleaned, forKey: persistedOriginKey)
        }
    }
    #endif

    public static func configuredCollectorOrigin() -> String? {
        let origin = collectorOrigin()
        return origin.isEmpty ? nil : origin
    }

    public static func record(_ event: String, fields: [String: Any] = [:]) {
        #if DEBUG
        var payload = sanitizeDictionary(fields)
        payload["app_id"] = "phone-dsh"
        payload["event"] = event
        payload["platform"] = "ios"
        payload["ts_ms"] = Int64(Date().timeIntervalSince1970 * 1000)

        TelemetryStore.shared.append(payload)

        guard ProcessInfo.processInfo.environment["XCTestConfigurationFilePath"] == nil else {
            return
        }
        guard let origin = configuredCollectorOrigin(),
              let url = URL(string: "\(origin)/ingest"),
              let scheme = url.scheme?.lowercased(),
              scheme == "http" || scheme == "https",
              url.host != nil else {
            return
        }
        TelemetryStore.shared.post(payload: payload, to: url)
        #endif
    }

    public static func recentEventsJSON() -> [[String: Any]] {
        #if DEBUG
        return TelemetryStore.shared.snapshot()
        #else
        return []
        #endif
    }

    /// `Documents/debug-telemetry.jsonl` — the file `devicectl device copy from`
    /// pulls. `nil` only when the container has no Documents directory.
    public static func debugLogURL() -> URL? {
        #if DEBUG
        return TelemetryStore.shared.fileURL
        #else
        return nil
        #endif
    }

    /// The active links from `getifaddrs()`, one entry per interface name:
    /// the Wi-Fi (`en0`), cellular (`pdp_ip0`), bridge and tunnel (`utun*`)
    /// names, their addresses and their `IFF_*` flags.
    ///
    /// A discovery or collector failure is almost always a statement about this
    /// list — a `utun*` holding the default route, a Wi-Fi on another subnet, a
    /// `pdp_ip0` that is the only UP link — and a device has no `ifconfig`. It is
    /// recorded at `app.launch` and at every `lan.scan.start`.
    public static func networkInterfaces() -> [[String: Any]] {
        #if DEBUG
        var head: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&head) == 0, let first = head else { return [] }
        defer { freeifaddrs(head) }

        var order: [String] = []
        var rows: [String: [String: Any]] = [:]
        for pointer in sequence(first: first, next: { $0.pointee.ifa_next }) {
            let entry = pointer.pointee
            guard let rawName = entry.ifa_name else { continue }
            let name = String(cString: rawName)
            if rows[name] == nil { order.append(name) }
            var row = rows[name] ?? ["name": name]
            row["ifa_flags"] = Int(entry.ifa_flags)
            row["flags"] = flagsDescription(entry.ifa_flags)
            if let address = entry.ifa_addr {
                switch Int32(address.pointee.sa_family) {
                case AF_INET:
                    appendAddress(&row, key: "ipv4", address: address, family: AF_INET)
                    if let mask = entry.ifa_netmask {
                        appendAddress(&row, key: "netmask", address: mask, family: AF_INET)
                    }
                case AF_INET6:
                    appendAddress(&row, key: "ipv6", address: address, family: AF_INET6)
                default:
                    break
                }
            }
            // A tunnel/bridge reports its far end here, which is what tells a
            // VPN's `utun*` apart from the LAN-facing link.
            if entry.ifa_flags & UInt32(IFF_POINTOPOINT) != 0, let peer = entry.ifa_dstaddr {
                appendAddress(&row, key: "peer", address: peer, family: Int32(peer.pointee.sa_family))
            }
            rows[name] = row
        }
        return order.compactMap { rows[$0] }
        #else
        return []
        #endif
    }

    #if DEBUG
    private static func appendAddress(_ row: inout [String: Any], key: String,
                                      address: UnsafeMutablePointer<sockaddr>, family: Int32) {
        var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
        let length = socklen_t(family == AF_INET ? MemoryLayout<sockaddr_in>.size
                                                : MemoryLayout<sockaddr_in6>.size)
        let status = getnameinfo(address, length, &host, socklen_t(host.count),
                                 nil, 0, NI_NUMERICHOST)
        guard status == 0, !host.isEmpty else { return }
        // An IPv6 link-local address carries `%en0`; the interface name is a
        // field of the same row, so the suffix is redundant noise.
        let text = String(cString: host)
        let trimmed = text.firstIndex(of: "%").map { String(text[text.startIndex..<$0]) } ?? text
        var list = row[key] as? [String] ?? []
        list.append(trimmed)
        row[key] = list
    }

    /// `IFF_UP|IFF_BROADCAST|…`: the flags a diagnostics reader compares against
    /// the interface name (`utun*` is `POINTOPOINT`, Wi-Fi is `BROADCAST|MULTICAST`).
    private static func flagsDescription(_ flags: UInt32) -> String {
        let known: [(UInt32, String)] = [
            (UInt32(IFF_UP), "UP"),
            (UInt32(IFF_BROADCAST), "BROADCAST"),
            (UInt32(IFF_DEBUG), "DEBUG"),
            (UInt32(IFF_LOOPBACK), "LOOPBACK"),
            (UInt32(IFF_POINTOPOINT), "POINTOPOINT"),
            (UInt32(IFF_NOTRAILERS), "NOTRAILERS"),
            (UInt32(IFF_RUNNING), "RUNNING"),
            (UInt32(IFF_NOARP), "NOARP"),
            (UInt32(IFF_PROMISC), "PROMISC"),
            (UInt32(IFF_ALLMULTI), "ALLMULTI"),
            (UInt32(IFF_OACTIVE), "OACTIVE"),
            (UInt32(IFF_SIMPLEX), "SIMPLEX"),
            (UInt32(IFF_MULTICAST), "MULTICAST"),
        ]
        var names: [String] = []
        var remaining = flags
        for (bit, name) in known where flags & bit != 0 {
            names.append(name)
            remaining &= ~bit
        }
        if remaining != 0 { names.append(String(format: "0x%x", remaining)) }
        return names.joined(separator: "|")
    }
    #endif

    public static func preview(_ text: String, maxChars: Int = 300) -> String {
        guard maxChars > 0 else { return "" }
        let cleaned = text.replacingOccurrences(of: "\0", with: "")
        if cleaned.count <= maxChars {
            return cleaned
        }
        return String(cleaned.prefix(maxChars)) + "…"
    }

    #if DEBUG
    internal static func durationMs(_ duration: Duration) -> Int {
        let components = duration.components
        return max(0, Int(components.seconds * 1000 + components.attoseconds / 1_000_000_000_000_000))
    }

    /// The exact bytes one mirrored event appends: a compact JSON object and a
    /// newline. `nil` when the payload is not JSON-serialisable, which is the
    /// only case the mirror may silently drop.
    internal static func debugLogLine(_ event: [String: Any]) -> Data? {
        guard JSONSerialization.isValidJSONObject(event),
              let data = try? JSONSerialization.data(withJSONObject: event, options: [.sortedKeys])
        else { return nil }
        var line = data
        line.append(0x0A)
        return line
    }

    /// Rotate before the append would cross the cap. A single line larger than
    /// the cap still rotates once, and an empty file never rotates.
    internal static func shouldRotate(currentBytes: Int, appending count: Int) -> Bool {
        currentBytes > 0 && currentBytes + count > debugLogMaximumBytes
    }

    /// Blocks until every queued ring/file write has landed. Tests use it;
    /// production never waits on telemetry.
    internal static func flushForTesting() {
        #if DEBUG
        TelemetryStore.shared.waitForIdle()
        #endif
    }

    private static func stripTrailingSlash(_ value: String) -> String {
        var result = value
        while result.hasSuffix("/") {
            result.removeLast()
        }
        return result
    }

    private static func sanitizeDictionary(_ dict: [String: Any]) -> [String: Any] {
        var out: [String: Any] = [:]
        out.reserveCapacity(dict.count + 3)
        for (key, rawValue) in dict {
            if let optional = rawValue as? TelemetryOptional {
                guard let unwrapped = optional.unwrappedValue else { continue }
                out[key] = sanitizeValue(unwrapped)
            } else {
                out[key] = sanitizeValue(rawValue)
            }
        }
        return out
    }

    private static func sanitizeValue(_ rawValue: Any) -> Any {
        if let optional = rawValue as? TelemetryOptional {
            guard let unwrapped = optional.unwrappedValue else { return NSNull() }
            return sanitizeValue(unwrapped)
        }
        if type(of: rawValue) == Bool.self, let boolValue = rawValue as? Bool {
            return boolValue
        }
        switch rawValue {
        case let value as String:
            return value
        case let value as Int:
            return value
        case let value as Int64:
            return value
        case let value as Int32:
            return Int(value)
        case let value as Int16:
            return Int(value)
        case let value as Int8:
            return Int(value)
        case let value as UInt:
            return value
        case let value as UInt64:
            return value
        case let value as UInt32:
            return UInt64(value)
        case let value as UInt16:
            return Int(value)
        case let value as UInt8:
            return Int(value)
        case let value as Double:
            return value.isFinite ? value : String(describing: value)
        case let value as Float:
            return value.isFinite ? Double(value) : String(describing: value)
        case let value as NSNumber:
            if CFGetTypeID(value) == CFBooleanGetTypeID() {
                return value.boolValue
            }
            let doubleValue = value.doubleValue
            return doubleValue.isFinite ? value : value.stringValue
        case is NSNull:
            return NSNull()
        case let value as [String: Any]:
            return sanitizeDictionary(value)
        case let value as [Any]:
            return value.map { sanitizeValue($0) }
        default:
            return String(describing: rawValue)
        }
    }
    #endif
}

#if DEBUG
private protocol TelemetryOptional {
    var unwrappedValue: Any? { get }
}

extension Optional: TelemetryOptional {
    fileprivate var unwrappedValue: Any? {
        switch self {
        case .some(let value): return value
        case .none: return nil
        }
    }
}

private struct TelemetryBox<T>: @unchecked Sendable {
    let value: T
}

private final class TelemetryStore: @unchecked Sendable {
    static let shared = TelemetryStore()
    private static let capacity = 80

    private let lock = NSLock()
    private var ring: [[String: Any]] = []
    /// Written under `lock`; the file itself is appended on `queue`.
    private var postFailures = 0
    private var reportedDeliverySuccess = false
    private let queue = DispatchQueue(label: "phone-dsh.adb.telemetry", qos: .utility)
    private let session: URLSession
    /// `Documents/debug-telemetry.jsonl`, the USB-pullable mirror of every event.
    let fileURL: URL?
    let rotatedFileURL: URL?

    private init() {
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = 1.5
        config.timeoutIntervalForResource = 2.0
        config.waitsForConnectivity = false
        config.requestCachePolicy = .reloadIgnoringLocalCacheData
        config.urlCache = nil
        self.session = URLSession(configuration: config)
        self.ring.reserveCapacity(Self.capacity)

        let documents = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first
        let file = documents?.appendingPathComponent(ADBTelemetry.debugLogFileName)
        self.fileURL = file
        self.rotatedFileURL = documents?.appendingPathComponent("debug-telemetry.1.jsonl")
    }

    /// Ring entry **and** its JSONL mirror. A collector that never answers —
    /// wrong origin, ATS denial, a VPN that swallows the subnet — must still
    /// leave a file on the device for the next USB pull.
    func append(_ event: [String: Any]) {
        lock.lock()
        if ring.count >= Self.capacity {
            ring.removeFirst(ring.count - Self.capacity + 1)
        }
        ring.append(event)
        lock.unlock()
        mirror(event)
    }

    func snapshot() -> [[String: Any]] {
        lock.lock()
        let copy = ring
        lock.unlock()
        return copy
    }

    func post(payload: [String: Any], to url: URL) {
        let boxed = TelemetryBox(value: payload)
        queue.async { [session, weak self] in
            guard JSONSerialization.isValidJSONObject(boxed.value),
                  let body = try? JSONSerialization.data(withJSONObject: boxed.value, options: []) else {
                return
            }
            var request = URLRequest(url: url)
            request.httpMethod = "POST"
            request.setValue("application/json; charset=utf-8", forHTTPHeaderField: "Content-Type")
            request.httpBody = body
            session.dataTask(with: request) { _, response, error in
                self?.noteDelivery(url: url, response: response as? HTTPURLResponse, error: error)
            }.resume()
        }
    }

    /// `POST /ingest` had no completion handler before, so `{ _, _, _ in }`
    /// discarded the only evidence a device run can produce. Now the exact
    /// `NSError` (domain, code, description, underlying cause) and a non-2xx
    /// status are recorded locally — and only locally, so a failing collector
    /// cannot feed its own failure back into another POST.
    private func noteDelivery(url: URL, response: HTTPURLResponse?, error: Error?) {
        var fields: [String: Any] = ["url": url.absoluteString]
        var failure = false
        if let error {
            let nsError = error as NSError
            fields["error_domain"] = nsError.domain
            fields["error_code"] = nsError.code
            fields["error"] = nsError.localizedDescription
            if let underlying = nsError.userInfo[NSUnderlyingErrorKey] as? NSError {
                fields["underlying_domain"] = underlying.domain
                fields["underlying_code"] = underlying.code
                fields["underlying_error"] = underlying.localizedDescription
            }
            failure = true
        } else if let response {
            fields["status"] = response.statusCode
            failure = !(200...299).contains(response.statusCode)
        }

        if failure {
            lock.lock()
            let attempt = postFailures + 1
            postFailures = attempt
            lock.unlock()
            guard attempt <= ADBTelemetry.debugLogMaximumPOSTFailures else { return }
            fields["attempt"] = attempt
            fields["logged_limit"] = ADBTelemetry.debugLogMaximumPOSTFailures
            emitLocally("telemetry.post.fail", fields: fields)
            return
        }

        // One success line per launch is the proof the network path works; an
        // event stream that keeps posting needs no second copy.
        lock.lock()
        let isFirstSuccess = !reportedDeliverySuccess
        reportedDeliverySuccess = true
        lock.unlock()
        guard isFirstSuccess else { return }
        emitLocally("telemetry.post.ok", fields: fields)
    }

    /// A locally generated event: ring + file, never a POST.
    private func emitLocally(_ event: String, fields: [String: Any]) {
        var payload = fields
        payload["app_id"] = "phone-dsh"
        payload["event"] = event
        payload["platform"] = "ios"
        payload["ts_ms"] = Int64(Date().timeIntervalSince1970 * 1000)
        append(payload)
    }

    private func mirror(_ event: [String: Any]) {
        guard fileURL != nil, let line = ADBTelemetry.debugLogLine(event) else { return }
        queue.async { [weak self] in self?.appendToFile(line) }
    }

    /// Runs on `queue` only, so rotation and appends cannot interleave.
    private func appendToFile(_ line: Data) {
        guard let fileURL, let rotatedFileURL else { return }
        let path = fileURL.path
        let manager = FileManager.default
        let current = ((try? manager.attributesOfItem(atPath: path))?[.size] as? NSNumber)?.intValue ?? 0
        if ADBTelemetry.shouldRotate(currentBytes: current, appending: line.count) {
            try? manager.removeItem(at: rotatedFileURL)
            try? manager.moveItem(at: fileURL, to: rotatedFileURL)
        }
        let descriptor = open(path, O_WRONLY | O_CREAT | O_APPEND, 0o600)
        guard descriptor >= 0 else { return }
        defer { close(descriptor) }
        line.withUnsafeBytes { buffer in
            guard let base = buffer.baseAddress else { return }
            var written = 0
            while written < buffer.count {
                let count = write(descriptor, base.advanced(by: written), buffer.count - written)
                // A short or interrupted write (EINTR) retries the remainder;
                // a hard error stops, because the next line will append again.
                if count <= 0 { break }
                written += count
            }
        }
    }
    /// Blocks until every queued file append has landed; used only by tests.
    func waitForIdle() {
        queue.sync {}
    }
}
#endif
