// SPDX-License-Identifier: MIT

import Foundation

/// P26 host tools of `metalio-elf-app-v1` (spec/device/v1/metalio-elf-app.md §4).
/// PhoneDSHBot depends on neither the firmware builder nor the probe app's HTTP/WS uploader:
/// every device and build effect is injected into `MetalioAppToolHost` through closures.
public enum MetalioAppToolNames {
    public static let connect = "MetalioConnect"
    public static let build = "MetalioAppBuild"
    public static let list = "MetalioAppList"
    public static let install = "MetalioAppInstall"
    public static let remove = "MetalioAppRemove"
    public static let all: [String] = [connect, build, list, install, remove]
    public static func handles(_ name: String) -> Bool { all.contains(name) }
}

/// §1–§2: binding key and strict LAN IPv4 / open-device-v1 enrollment / app metadata validators.
public enum MetalioAppBinding {
    public static let key = DeviceBotKey.metalio
    public static let defaultHotspotHost = "192.168.4.1"
    public static let maxSourceBytes = 262_144
    public static let maxIconPbmBytes = 32_768
    public static let maxAppNameLength = 40
    public static let maxInstalledNameLength = 72
    public static let maxAppIdLength = 48
    public static let maxEnrollmentJsonBytes = 512
    public static let minEnrollmentTokenBytes = 32
    public static let maxEnrollmentTokenBytes = 128
    public static let maxEnrollmentPins = 2

    public static func matches(_ candidate: String) -> Bool {
        DeviceBotKey.isMetalioKey(candidate)
    }

    /// Accepts only RFC 1918 (`10/8`, `172.16/12`, `192.168/16`, including `192.168.4.1`)
    /// and link-local (`169.254/16`) dotted-quad IPv4 literals.
    public static func isPrivateLANIPv4(_ host: String) -> Bool {
        let parts = host.split(separator: ".", omittingEmptySubsequences: false)
        guard parts.count == 4 else { return false }
        var octets: [Int] = []
        for part in parts {
            guard !part.isEmpty, part.count <= 3, part.allSatisfy({ $0 >= "0" && $0 <= "9" }) else { return false }
            if part.count > 1 && part.first == "0" { return false }
            guard let v = Int(part), (0...255).contains(v) else { return false }
            octets.append(v)
        }
        let a = octets[0], b = octets[1]
        return a == 10 || (a == 172 && (16...31).contains(b)) || (a == 192 && b == 168) || (a == 169 && b == 254)
    }

    /// Normalizes a user-supplied Metalio transfer address: accepts bare private IPv4
    /// (`192.168.1.50`, `192.168.4.1`) or `http://<private-ipv4>/` (port 80 or omitted).
    public static func normalizeTransferHost(_ raw: String) -> String? {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return nil }
        if isPrivateLANIPv4(trimmed) { return trimmed }
        guard let components = URLComponents(string: trimmed),
              components.scheme?.lowercased() == "http",
              (components.port == nil || components.port == 80),
              let host = components.host,
              isPrivateLANIPv4(host) else {
            return nil
        }
        return host
    }

    /// `spec/device/v1/lan-mcp.md` `lan-names-v2` hostname canonicalizer (`canon(t)`).
    /// Rejects non-ASCII, empty/overlong labels, leading/trailing hyphens, `xn--` A-labels,
    /// and numeric or `0x` hex final labels (including IPv4 literals).
    public static func canonicalLANHostname(_ value: String) -> String? {
        let rawBytes = Array(value.utf8)
        guard rawBytes.count <= 254, rawBytes.allSatisfy({ $0 < 0x80 }) else { return nil }
        let stripped = value.hasSuffix(".") ? String(value.dropLast()) : value
        let host = String(stripped.utf8.map { b -> Character in
            (b >= 65 && b <= 90) ? Character(UnicodeScalar(b + 32)) : Character(UnicodeScalar(b))
        })
        guard !host.isEmpty, host.utf8.count <= 253 else { return nil }
        let labels = host.split(separator: ".", omittingEmptySubsequences: false)
        for label in labels {
            let bytes = Array(label.utf8)
            guard (1...63).contains(bytes.count),
                  let first = bytes.first, let last = bytes.last,
                  isASCIIAlphaNum(first), isASCIIAlphaNum(last),
                  bytes.allSatisfy({ isASCIIAlphaNum($0) || $0 == 45 /* '-' */ }) else {
                return nil
            }
            if label.hasPrefix("xn--") { return nil }
        }
        guard let finalLabel = labels.last else { return nil }
        let finalBytes = finalLabel.utf8
        let allDecimal = finalBytes.allSatisfy { (48...57).contains($0) }
        let isHex = finalLabel.hasPrefix("0x") && finalBytes.dropFirst(2).allSatisfy {
            (48...57).contains($0) || (97...102).contains($0)
        }
        guard !allDecimal, !isHex else { return nil }
        return host
    }

    // The enrollment parser and the `pdsh-lan-pair-v1` codec live in `PhoneDSHLAN`
    // (`OpenDeviceEnrollmentBundle.parse` / `OpenDeviceLanPairRequest`). This module only
    // carries the value types and the Bot-key/transport resolution the host closures use.

    private static func isASCIIAlphaNum(_ byte: UInt8) -> Bool {
        (48...57).contains(byte) || (97...122).contains(byte)
    }

    /// Matches stock Metalio `AppStoreIsValidAppId` (`^[a-z][a-z0-9_-]{0,47}$`).
    public static func isValidAppId(_ value: String) -> Bool {
        let bytes = Array(value.utf8)
        guard !bytes.isEmpty, bytes.count <= maxAppIdLength else { return false }
        guard bytes[0] >= 97 && bytes[0] <= 122 else { return false }
        return bytes.allSatisfy {
            ($0 >= 97 && $0 <= 122) || ($0 >= 48 && $0 <= 57) || $0 == 95 || $0 == 45
        }
    }

    /// Matches stock Metalio `AppStoreParseVersion` (`X.Y.Z`, no leading zeros except `0`).
    public static func isValidVersion(_ value: String) -> Bool {
        let parts = value.split(separator: ".", omittingEmptySubsequences: false)
        guard parts.count == 3, value.utf8.count <= 20 else { return false }
        for part in parts {
            guard !part.isEmpty, part.count <= 6,
                  part.unicodeScalars.allSatisfy({ $0.value >= 0x30 && $0.value <= 0x39 }) else {
                return false
            }
            if part.count > 1, part.first == "0" { return false }
        }
        return true
    }

    /// Validates a display/installed app name (safe for FAT32 directory names on SD card).
    public static func isValidAppName(_ value: String, maxBytes: Int = maxAppNameLength) -> Bool {
        let trimmed = value.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, trimmed.utf8.count <= maxBytes else { return false }
        if trimmed.first == "." || trimmed.last == "." { return false }
        let forbidden: Set<Unicode.Scalar> = ["/", "\\", ":", "*", "?", "\"", "<", ">", "|"]
        for scalar in trimmed.unicodeScalars {
            if scalar.value < 0x20 || scalar.value == 0x7F || forbidden.contains(scalar) {
                return false
            }
        }
        return true
    }

    public static func isValidSha256(_ value: String) -> Bool {
        value.utf8.count == 64 && value.utf8.allSatisfy {
            ($0 >= 48 && $0 <= 57) || ($0 >= 97 && $0 <= 102)
        }
    }

    /// Derives the canonical `metalio:<id>` device-Bot key and optional migration alias for a Metalio
    /// E-Ink 4 Plus unit while preventing duplicate Bots across multi-unit setups and transport
    /// switches (stock IP/hotspot <-> `open-device-v1` hostname / `device.meta.device_id`).
    public static func resolveBotBinding(
        host: String,
        deviceID: String? = nil,
        knownHostDeviceIDs: [String: String] = [:],
        bindings: [String: String]
    ) -> MetalioBotBindingResolution {
        let trimmedHost = host.trimmingCharacters(in: .whitespacesAndNewlines)
        let normalizedHostKey = trimmedHost.isEmpty ? nil : DeviceBotKey.metalio(deviceID: trimmedHost)
        let canonicalHostLookup = canonicalLANHostname(trimmedHost) ?? trimmedHost.lowercased()
        let trimmedDeviceID = deviceID?.trimmingCharacters(in: .whitespacesAndNewlines)
        let effectiveDeviceID = (trimmedDeviceID?.isEmpty == false ? trimmedDeviceID : nil)
            ?? (!canonicalHostLookup.isEmpty ? knownHostDeviceIDs[canonicalHostLookup] : nil)
        let normalizedDeviceKey = effectiveDeviceID.flatMap { DeviceBotKey.metalio(deviceID: $0) }

        guard let primaryKey = normalizedDeviceKey ?? normalizedHostKey else {
            return MetalioBotBindingResolution(key: DeviceBotKey.metalio, alias: nil)
        }

        if bindings[primaryKey] != nil {
            return MetalioBotBindingResolution(key: primaryKey, alias: nil)
        }

        if let normalizedDeviceKey, primaryKey == normalizedDeviceKey,
           let normalizedHostKey, normalizedHostKey != primaryKey,
           bindings[normalizedHostKey] != nil {
            return MetalioBotBindingResolution(key: primaryKey, alias: normalizedHostKey)
        }

        if let legacy = DeviceBotBinding.metalioLegacyAlias(forKey: primaryKey, bindings: bindings),
           bindings[legacy] != nil {
            return MetalioBotBindingResolution(key: primaryKey, alias: legacy)
        }

        let isOpenDeviceTarget = normalizedDeviceKey != nil
            || (!trimmedHost.isEmpty && canonicalLANHostname(trimmedHost) != nil)
        if isOpenDeviceTarget,
           let hotspotKey = DeviceBotKey.metalio(deviceID: defaultHotspotHost),
           hotspotKey != primaryKey,
           bindings[hotspotKey] != nil {
            let otherSpecificKeys = bindings.keys.filter {
                DeviceBotKey.isMetalioKey($0)
                    && $0 != DeviceBotKey.metalio
                    && $0 != hotspotKey
                    && $0 != primaryKey
            }
            if otherSpecificKeys.isEmpty {
                return MetalioBotBindingResolution(key: primaryKey, alias: hotspotKey)
            }
        }

        return MetalioBotBindingResolution(key: primaryKey, alias: nil)
    }

    /// Resolves the actual reconnect target (Open-Device HTTPS URL, Stock IPv4 host, or `.needsPairing`)
    /// for a Metalio reconnect request. Never treats a bound `deviceId` UUID as a stock IPv4 host (#290).
    public static func resolveReconnectTarget(
        requestedTarget: String?,
        deviceID: String? = nil,
        knownDeviceURLs: [String: String] = [:],
        enrolledURLs: [String] = [],
        lastOpenDeviceURL: String? = nil,
        lastHost: String? = nil,
        lastMode: MetalioTransportMode = .stock
    ) -> MetalioReconnectTarget {
        func normalizedHost(of raw: String) -> String? {
            let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            guard !trimmed.isEmpty else { return nil }
            if trimmed.contains("://"), let host = URL(string: trimmed)?.host?.lowercased(), !host.isEmpty {
                return host.hasSuffix(".") ? String(host.dropLast()) : host
            }
            if let canonical = canonicalLANHostname(trimmed) {
                return canonical
            }
            return nil
        }

        func findEnrolledURL(matching candidate: String) -> String? {
            let trimmed = candidate.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !trimmed.isEmpty else { return nil }
            if let exact = enrolledURLs.first(where: { $0.caseInsensitiveCompare(trimmed) == .orderedSame }) {
                return exact
            }
            if let candidateHost = normalizedHost(of: trimmed) {
                if let hostMatch = enrolledURLs.first(where: { normalizedHost(of: $0) == candidateHost }) {
                    return hostMatch
                }
            }
            return nil
        }

        let req = requestedTarget?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let devID = deviceID?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""

        // 1. Direct match on requested URL, enrolled hostname, known deviceId->URL mapping, or valid stock IPv4.
        if !req.isEmpty {
            if let enrolled = findEnrolledURL(matching: req) {
                return .openDeviceURL(enrolled)
            }
            if let mapped = knownDeviceURLs[req.lowercased()],
               let enrolled = findEnrolledURL(matching: mapped) {
                return .openDeviceURL(enrolled)
            }
            if let stock = normalizeTransferHost(req) {
                return .stockHost(stock)
            }
        }

        // 2. Explicit deviceID -> known enrolled URL or hostname match.
        if !devID.isEmpty {
            if let mapped = knownDeviceURLs[devID.lowercased()],
               let enrolled = findEnrolledURL(matching: mapped) {
                return .openDeviceURL(enrolled)
            }
            if let enrolled = findEnrolledURL(matching: devID) {
                return .openDeviceURL(enrolled)
            }
        }

        // 3. Fallback for single-device / legacy UUID-bound setups: lastOpenDeviceURL or sole enrolled Metalio.
        if let lastURL = lastOpenDeviceURL?.trimmingCharacters(in: .whitespacesAndNewlines),
           !lastURL.isEmpty,
           let enrolled = findEnrolledURL(matching: lastURL) {
            return .openDeviceURL(enrolled)
        }
        if enrolledURLs.count == 1 {
            return .openDeviceURL(enrolledURLs[0])
        }
        let metalioEnrolled = enrolledURLs.filter { (normalizedHost(of: $0) ?? "").contains("metalio") }
        if metalioEnrolled.count == 1 {
            return .openDeviceURL(metalioEnrolled[0])
        }

        // 4. Stock IPv4 fallback ONLY when no non-IPv4 UUID/hostname was requested.
        if req.isEmpty, lastMode == .stock,
           let savedHost = lastHost?.trimmingCharacters(in: .whitespacesAndNewlines),
           let stock = normalizeTransferHost(savedHost) {
            return .stockHost(stock)
        }

        return .needsPairing
    }

    /// Determines whether a bound Metalio unit matches the currently active connection,
    /// properly handling UUID `deviceId` bindings (`device.meta.device_id`) as well as host bindings (#290).
    public static func isBoundUnitOnline(
        activeHost: String?,
        activeOpenDeviceURL: String?,
        activeDeviceID: String?,
        unitDeviceID: String?,
        knownDeviceURLs: [String: String] = [:],
        totalMetalioBots: Int = 1
    ) -> Bool {
        guard let activeHost = activeHost?.trimmingCharacters(in: .whitespacesAndNewlines),
              !activeHost.isEmpty else {
            return false
        }
        guard let devID = unitDeviceID?.trimmingCharacters(in: .whitespacesAndNewlines),
              !devID.isEmpty else {
            return true
        }
        if let activeDeviceID = activeDeviceID?.trimmingCharacters(in: .whitespacesAndNewlines),
           !activeDeviceID.isEmpty,
           activeDeviceID.caseInsensitiveCompare(devID) == .orderedSame {
            return true
        }
        if activeHost.caseInsensitiveCompare(devID) == .orderedSame {
            return true
        }
        if let mappedURL = knownDeviceURLs[devID.lowercased()],
           let activeURL = activeOpenDeviceURL,
           mappedURL.caseInsensitiveCompare(activeURL) == .orderedSame {
            return true
        }
        return totalMetalioBots <= 1
    }

    /// Returns a human-readable host/model subtitle for a bound Metalio unit, NEVER leaking a raw UUID (#293).
    public static func displayHostForBoundUnit(
        unitDeviceID: String?,
        activeHost: String?,
        activeDeviceID: String?,
        lastHost: String?,
        knownDeviceURLs: [String: String] = [:],
        enrolledURLs: [String] = []
    ) -> String {
        func safeHost(_ raw: String?) -> String? {
            guard let raw = raw?.trimmingCharacters(in: .whitespacesAndNewlines), !raw.isEmpty else {
                return nil
            }
            if UUID(uuidString: raw) != nil {
                return nil
            }
            if raw.contains("://"), let host = URL(string: raw)?.host, !host.isEmpty {
                return host.hasSuffix(".") ? String(host.dropLast()) : host
            }
            return raw
        }

        if let devID = unitDeviceID?.trimmingCharacters(in: .whitespacesAndNewlines), !devID.isEmpty {
            if let mapped = knownDeviceURLs[devID.lowercased()], let host = safeHost(mapped) {
                return host
            }
            if let activeDeviceID, activeDeviceID.caseInsensitiveCompare(devID) == .orderedSame,
               let host = safeHost(activeHost) {
                return host
            }
            if let host = safeHost(devID) {
                return host
            }
        }
        if let host = safeHost(activeHost) {
            return host
        }
        if let host = safeHost(lastHost) {
            return host
        }
        for url in enrolledURLs {
            if let host = safeHost(url), host.lowercased().contains("metalio") {
                return host
            }
        }
        return "Metalio E-Ink 4 Plus"
    }
}

/// Deterministic LRU cache for session-scoped Metalio ELF build artifacts.
/// Guarantees that inserting a new build never evicts the most recently stored or looked-up build.
public struct MetalioBuildCache<Value: Sendable>: Sendable {
    public let capacity: Int
    private var entries: [String: Value] = [:]
    private var recencyOrder: [String] = []

    public init(capacity: Int = 16) {
        self.capacity = max(1, capacity)
    }

    public var count: Int { entries.count }

    public mutating func store(key: String, value: Value) {
        entries[key] = value
        if let idx = recencyOrder.firstIndex(of: key) {
            recencyOrder.remove(at: idx)
        }
        recencyOrder.append(key)
        while recencyOrder.count > capacity {
            let evicted = recencyOrder.removeFirst()
            entries.removeValue(forKey: evicted)
        }
    }

    public mutating func lookup(key: String) -> Value? {
        guard let value = entries[key] else { return nil }
        if let idx = recencyOrder.firstIndex(of: key) {
            recencyOrder.remove(at: idx)
            recencyOrder.append(key)
        }
        return value
    }

    public mutating func removeAll() {
        entries.removeAll()
        recencyOrder.removeAll()
    }
}

public struct MetalioBotBindingResolution: Sendable, Equatable {
    public let key: String
    public let alias: String?

    public init(key: String, alias: String?) {
        self.key = key
        self.alias = alias
    }
}

public enum MetalioReconnectTarget: Sendable, Equatable {
    case openDeviceURL(String)
    case stockHost(String)
    case needsPairing
}

// MARK: - Values exchanged with injected host closures

public enum MetalioTransportMode: String, Sendable, Equatable, Codable {
    case stock = "stock"
    case openDevice = "open-device-v1"
}

/// Validated `pdsh-enroll-v1` enrollment bundle for native App-to-Host `open-device-v1`
/// pinned LAN HTTPS enrollment. Strictly native host-side only: never exposed on LLM tool
/// schemas or arguments. `description` / `debugDescription` always redact `token`.
public struct MetalioEnrollmentBundle: Sendable, Equatable, CustomStringConvertible, CustomDebugStringConvertible {
    public var version: Int
    public var url: String
    public var host: String
    public var port: Int
    public var pins: [String]
    public var token: String

    public init(version: Int = 1, url: String, host: String, port: Int, pins: [String], token: String) {
        self.version = version
        self.url = url
        self.host = host
        self.port = port
        self.pins = pins
        self.token = token
    }

    /// Canonical `https://H[:port]` origin (omits `:443`).
    public var baseOrigin: String {
        port == 443 ? "https://\(host)" : "https://\(host):\(port)"
    }

    public var description: String {
        "MetalioEnrollmentBundle(v:\(version), url:\(url), pins:\(pins.count), token:<redacted>)"
    }

    public var debugDescription: String { description }
}

public struct MetalioInstalledApp: Sendable, Equatable {
    public var name: String
    public var isDirectory: Bool
    public var sizeBytes: UInt64

    public init(name: String, isDirectory: Bool = true, sizeBytes: UInt64 = 0) {
        self.name = name
        self.isDirectory = isDirectory
        self.sizeBytes = sizeBytes
    }
}

public struct MetalioDeviceSnapshot: Sendable, Equatable {
    public var host: String
    public var sdMounted: Bool
    public var totalBytes: UInt64
    public var freeBytes: UInt64
    public var apps: [MetalioInstalledApp]
    public var transport: MetalioTransportMode

    public init(host: String, sdMounted: Bool, totalBytes: UInt64, freeBytes: UInt64,
                apps: [MetalioInstalledApp], transport: MetalioTransportMode = .stock) {
        self.host = host
        self.sdMounted = sdMounted
        self.totalBytes = totalBytes
        self.freeBytes = freeBytes
        self.apps = apps
        self.transport = transport
    }
}

public struct MetalioConnectRequest: Sendable, Equatable {
    public var host: String?

    public init(host: String?) {
        self.host = host
    }
}

public enum MetalioConnectOutcome: Sendable, Equatable {
    case connected(MetalioDeviceSnapshot)
    case failed(code: String, message: String)
}

public struct MetalioBuildRequest: Sendable, Equatable {
    public var source: String?
    public var iconPbm: String?

    public init(source: String?, iconPbm: String? = nil) {
        self.source = source
        self.iconPbm = iconPbm
    }
}

public struct MetalioBuildInfo: Sendable, Equatable {
    public var elfSha256: String
    public var bytes: Int
    public var compileMs: Int
    public var linkMs: Int
    public var totalMs: Int

    public init(elfSha256: String, bytes: Int, compileMs: Int, linkMs: Int, totalMs: Int) {
        self.elfSha256 = elfSha256
        self.bytes = bytes
        self.compileMs = compileMs
        self.linkMs = linkMs
        self.totalMs = totalMs
    }
}

public enum MetalioBuildOutcome: Sendable, Equatable {
    case built(MetalioBuildInfo)
    case busy
    case failed(code: String, message: String)
}

public enum MetalioListOutcome: Sendable, Equatable {
    case loaded(MetalioDeviceSnapshot)
    case notConnected
    case failed(code: String, message: String)
}

public struct MetalioCachedBuild: Sendable, Equatable {
    public var elfSha256: String
    public var bytes: Int

    public init(elfSha256: String, bytes: Int) {
        self.elfSha256 = elfSha256
        self.bytes = bytes
    }
}

public struct MetalioInstallRequest: Sendable, Equatable {
    public var elfSha256: String
    public var appId: String
    public var name: String
    public var nameEn: String
    public var version: String
    public var description: String

    public init(elfSha256: String, appId: String, name: String,
                nameEn: String, version: String, description: String) {
        self.elfSha256 = elfSha256
        self.appId = appId
        self.name = name
        self.nameEn = nameEn
        self.version = version
        self.description = description
    }
}

public enum MetalioInstallOutcome: Sendable, Equatable {
    case installed(host: String, name: String, appId: String, bytes: Int, elapsedMs: Int)
    case notConnected
    case noBuild
    case failed(code: String, message: String)
}

public struct MetalioRemoveRequest: Sendable, Equatable {
    public var name: String
    public init(name: String) { self.name = name }
}

public enum MetalioRemoveOutcome: Sendable, Equatable {
    case removed(host: String, name: String, deletedCount: Int)
    case notConnected
    case failed(code: String, message: String)
}
