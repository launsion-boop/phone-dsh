// SPDX-License-Identifier: MIT
import Foundation
import Security

/// Non-secret errors emitted by `OpenDeviceTokenStore`. Never includes token material.
public enum OpenDeviceTokenStoreError: Error, Equatable, LocalizedError, Sendable {
    case invalidEndpoint
    case invalidToken
    case keychainFailure(OSStatus)

    public var errorDescription: String? {
        switch self {
        case .invalidEndpoint:
            return "Invalid open-device endpoint for Keychain token storage"
        case .invalidToken:
            return "Open-device Bearer token must be non-empty printable ASCII without whitespace"
        case .keychainFailure(let status):
            return "Failed to store open-device Bearer token in Keychain (OSStatus \(status))"
        }
    }
}

/// Internal abstraction over Apple Security framework Keychain operations so unit tests
/// can verify exact Keychain attributes, key normalization, and legacy migration deterministically.
internal protocol OpenDeviceKeychainBackend: Sendable {
    func add(service: String, account: String, data: Data, accessible: CFString) -> OSStatus
    func copy(service: String, account: String) -> (OSStatus, Data?)
    func delete(service: String, account: String?) -> OSStatus
}

private struct SystemOpenDeviceKeychainBackend: OpenDeviceKeychainBackend {
    func add(service: String, account: String, data: Data, accessible: CFString) -> OSStatus {
        let attrs: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecValueData as String: data,
            kSecAttrAccessible as String: accessible,
        ]
        return SecItemAdd(attrs as CFDictionary, nil)
    }

    func copy(service: String, account: String) -> (OSStatus, Data?) {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne,
        ]
        var result: AnyObject?
        let status = SecItemCopyMatching(query as CFDictionary, &result)
        guard status == errSecSuccess, let data = result as? Data else {
            return (status, nil)
        }
        return (status, data)
    }

    func delete(service: String, account: String?) -> OSStatus {
        var query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
        ]
        if let account {
            query[kSecAttrAccount as String] = account
        }
        return SecItemDelete(query as CFDictionary)
    }
}

/// Host-private Keychain store for per-device `open-device-v1` Bearer tokens.
///
/// Security invariants:
/// - Persists exclusively to Apple Keychain with `kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`.
/// - Never writes to `UserDefaults`, never logs tokens, and never echoes tokens in errors.
/// - Transparently migrates legacy Metalio Keychain items (`dev.phone-dsh.probe.metalio.open-device.token.v1`)
///   into the unified service namespace on read, and cleans both namespaces on save/delete.
public final class OpenDeviceTokenStore: Sendable {
    public static let shared = OpenDeviceTokenStore()

    public static let defaultService = "dev.phone-dsh.open-device.token.v1"
    public static let legacyMetalioService = "dev.phone-dsh.probe.metalio.open-device.token.v1"

    public let service: String
    public let legacyServices: [String]
    private let backend: any OpenDeviceKeychainBackend
    private let lock = NSLock()

    public init(
        service: String = OpenDeviceTokenStore.defaultService,
        legacyServices: [String] = [OpenDeviceTokenStore.legacyMetalioService]
    ) {
        self.service = service
        self.legacyServices = legacyServices.filter { $0 != service }
        self.backend = SystemOpenDeviceKeychainBackend()
    }

    internal init(
        service: String = OpenDeviceTokenStore.defaultService,
        legacyServices: [String] = [OpenDeviceTokenStore.legacyMetalioService],
        backend: any OpenDeviceKeychainBackend
    ) {
        self.service = service
        self.legacyServices = legacyServices.filter { $0 != service }
        self.backend = backend
    }

    /// Normalizes `(host, port)` to a canonical Keychain account key `<canon(host)>:<port>`.
    /// Port `<= 0` normalizes to `443`. Returns `nil` for invalid hostnames or out-of-range ports.
    public static func accountKey(host: String, port: Int) -> String? {
        let normalizedPort = port <= 0 ? 443 : port
        guard (1...65535).contains(normalizedPort),
              let canonicalHost = LANDeviceCandidate.hostname(host) else {
            return nil
        }
        return "\(canonicalHost):\(normalizedPort)"
    }

    /// Normalizes a canonical `https://{host}[:port]/mcp` URL to `<host>:<port>`.
    public static func accountKey(forURL url: String) -> String? {
        guard let endpoint = LANGrantTrigger.endpoint(forURL: url) else { return nil }
        return accountKey(host: endpoint.host, port: endpoint.port)
    }

    public func save(token: String, host: String, port: Int) throws {
        guard let account = Self.accountKey(host: host, port: port) else {
            throw OpenDeviceTokenStoreError.invalidEndpoint
        }
        guard !token.isEmpty,
              token.utf8.allSatisfy({ $0 >= 0x21 && $0 <= 0x7E }) else {
            throw OpenDeviceTokenStoreError.invalidToken
        }
        lock.lock()
        defer { lock.unlock() }
        // Clear any existing entry in the primary and legacy namespaces first.
        _ = backend.delete(service: service, account: account)
        for legacy in legacyServices {
            _ = backend.delete(service: legacy, account: account)
        }
        let status = backend.add(
            service: service,
            account: account,
            data: Data(token.utf8),
            accessible: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        )
        guard status == errSecSuccess else {
            throw OpenDeviceTokenStoreError.keychainFailure(status)
        }
    }

    public func save(token: String, forURL url: String) throws {
        guard let endpoint = LANGrantTrigger.endpoint(forURL: url) else {
            throw OpenDeviceTokenStoreError.invalidEndpoint
        }
        try save(token: token, host: endpoint.host, port: endpoint.port)
    }

    public func load(host: String, port: Int) -> String? {
        guard let account = Self.accountKey(host: host, port: port) else { return nil }
        lock.lock()
        defer { lock.unlock() }
        let (status, data) = backend.copy(service: service, account: account)
        if status == errSecSuccess, let data {
            let value = String(decoding: data, as: UTF8.self)
            if !value.isEmpty {
                return value
            }
        }
        // Only migrate from legacy namespaces when the primary item is genuinely absent
        // (never treat transient lock/Keychain errors such as errSecInteractionNotAllowed as missing).
        guard status == errSecItemNotFound else { return nil }

        // Transparently migrate from legacy service namespace(s) if present using add-only
        // semantics so a concurrent save of a newer token can never be overwritten.
        for legacy in legacyServices {
            let (legacyStatus, legacyData) = backend.copy(service: legacy, account: account)
            guard legacyStatus == errSecSuccess, let legacyData else { continue }
            let value = String(decoding: legacyData, as: UTF8.self)
            guard !value.isEmpty else { continue }
            let migrateStatus = backend.add(
                service: service,
                account: account,
                data: legacyData,
                accessible: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
            )
            if migrateStatus == errSecSuccess {
                let (verifyStatus, verifyData) = backend.copy(service: service, account: account)
                if verifyStatus == errSecSuccess, verifyData == legacyData {
                    _ = backend.delete(service: legacy, account: account)
                }
                return value
            }
            if migrateStatus == errSecDuplicateItem {
                let (currentStatus, currentData) = backend.copy(service: service, account: account)
                if currentStatus == errSecSuccess, let currentData {
                    let currentValue = String(decoding: currentData, as: UTF8.self)
                    if !currentValue.isEmpty {
                        _ = backend.delete(service: legacy, account: account)
                        return currentValue
                    }
                }
            }
            return value
        }
        return nil
    }

    public func load(forURL url: String) -> String? {
        guard let endpoint = LANGrantTrigger.endpoint(forURL: url) else { return nil }
        return load(host: endpoint.host, port: endpoint.port)
    }

    public func delete(host: String, port: Int) {
        guard let account = Self.accountKey(host: host, port: port) else { return }
        lock.lock()
        defer { lock.unlock() }
        _ = backend.delete(service: service, account: account)
        for legacy in legacyServices {
            _ = backend.delete(service: legacy, account: account)
        }
    }

    public func delete(forURL url: String) {
        guard let endpoint = LANGrantTrigger.endpoint(forURL: url) else { return }
        delete(host: endpoint.host, port: endpoint.port)
    }

    public func deleteAll() {
        lock.lock()
        defer { lock.unlock() }
        _ = backend.delete(service: service, account: nil)
        for legacy in legacyServices {
            _ = backend.delete(service: legacy, account: nil)
        }
    }
}
