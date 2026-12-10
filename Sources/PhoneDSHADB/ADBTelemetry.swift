// SPDX-License-Identifier: MIT
import Foundation

/// DEBUG-only local ADB telemetry ring buffer and opt-in fire-and-forget collector client.
/// Under Release (`!DEBUG`), recording is an immediate no-op with zero network activity.
/// In DEBUG builds, network delivery is disabled by default (`collectorOrigin()` returns `""`)
/// unless configured at runtime via `PDSH_TELEMETRY_URL`, `PDSH_TELEMETRY_ORIGIN`, or
/// `UserDefaults` (`phoneDSH.debug.telemetryOrigin` / `phoneDSH.debug.telemetryUrl`).
public enum ADBTelemetry {
    public static let defaultCollectorOrigin = ""
    private static let persistedOriginKey = "phoneDSH.debug.telemetryOrigin"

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
    private let queue = DispatchQueue(label: "phone-dsh.adb.telemetry", qos: .utility)
    private let session: URLSession

    private init() {
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = 1.5
        config.timeoutIntervalForResource = 2.0
        config.waitsForConnectivity = false
        config.requestCachePolicy = .reloadIgnoringLocalCacheData
        config.urlCache = nil
        self.session = URLSession(configuration: config)
        self.ring.reserveCapacity(Self.capacity)
    }

    func append(_ event: [String: Any]) {
        lock.lock()
        if ring.count >= Self.capacity {
            ring.removeFirst(ring.count - Self.capacity + 1)
        }
        ring.append(event)
        lock.unlock()
    }

    func snapshot() -> [[String: Any]] {
        lock.lock()
        let copy = ring
        lock.unlock()
        return copy
    }

    func post(payload: [String: Any], to url: URL) {
        let boxed = TelemetryBox(value: payload)
        queue.async { [session] in
            guard JSONSerialization.isValidJSONObject(boxed.value),
                  let body = try? JSONSerialization.data(withJSONObject: boxed.value, options: []) else {
                return
            }
            var request = URLRequest(url: url)
            request.httpMethod = "POST"
            request.setValue("application/json; charset=utf-8", forHTTPHeaderField: "Content-Type")
            request.httpBody = body
            session.dataTask(with: request) { _, _, _ in }.resume()
        }
    }
}
#endif
