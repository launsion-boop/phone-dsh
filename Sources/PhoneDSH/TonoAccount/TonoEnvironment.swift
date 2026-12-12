// SPDX-License-Identifier: MIT
// phone-dsh SDK — PhoneDSH: the two tono deployments, switched as one value.
//
// spec/v1/tono-account.md §12. The account service and the phone DSH cloud are
// two different services of the same deployment, so a host that could pick them
// independently could send a production credential to the development cloud.
// Here both origins are computed from one enumeration and nothing else, and the
// session record of each deployment is its own secret item.

import Foundation
import os

public enum TonoEnvironment: String, CaseIterable, Sendable, Equatable {
    case production
    case dev

    /// Release default and the answer for any unreadable preference (§12.3).
    public static let `default`: TonoEnvironment = .production

    public var accountOrigin: URL {
        switch self {
        case .production: return URL(string: "https://account.tonoai.cn")!
        case .dev: return URL(string: "https://account.dev.tonolive.cn")!
        }
    }

    public var cloudOrigin: URL {
        switch self {
        case .production: return URL(string: "https://pdsh.tonoai.cn")!
        case .dev: return URL(string: "https://pdsh.dev.tonolive.cn")!
        }
    }

    /// The §12.2 Keychain item account. `production` keeps the legacy name so an
    /// existing install stays signed in across the upgrade.
    public var sessionItemAccount: String {
        switch self {
        case .production: return "session"
        case .dev: return "session.dev"
        }
    }

    /// Debug-only label; never used as a wire value. Pure Chinese, so the two
    /// deployments read as one choice instead of「生产」vs「开发联调 dev」.
    public var title: String {
        switch self {
        case .production: return "生产环境"
        case .dev: return "测试联调"
        }
    }

    public var isDevelopment: Bool { self == .dev }

    /// The one required warning when the app is not on production (§12.5).
    public static let developmentWarning = "联调测试环境：仅账号/钱包/内购可用，模型与语音请切回生产"

    /// §12.3: the raw stored string for this deployment.
    public var storedValue: String { rawValue }

    /// §12.3: absent or unrecognised is `production`.
    public static func stored(_ raw: String?) -> TonoEnvironment {
        guard let raw, let value = TonoEnvironment(rawValue: raw) else { return .default }
        return value
    }
}

/// The seam that keeps the chosen deployment across launches (P18).
public protocol TonoEnvironmentStorage: Sendable {
    func load() -> String?
    func save(_ raw: String)
}

/// UserDefaults key `phone-dsh.tono.environment.v1` (§12.3).
public struct UserDefaultsTonoEnvironmentStorage: TonoEnvironmentStorage {
    public static let key = "phone-dsh.tono.environment.v1"
    private let defaults: UserDefaults

    public init(defaults: UserDefaults = .standard) {
        self.defaults = defaults
    }

    public func load() -> String? { defaults.string(forKey: Self.key) }

    public func save(_ raw: String) { defaults.set(raw, forKey: Self.key) }
}

/// Process-wide selection. Reading is lock-free enough for a view body; the write
/// goes to storage before it is published, so a crash cannot leave the in-memory
/// value ahead of the persisted one.
public final class TonoEnvironmentSelection: @unchecked Sendable {
    public static let shared = TonoEnvironmentSelection(storage: UserDefaultsTonoEnvironmentStorage())

    private let storage: any TonoEnvironmentStorage
    private let lock = OSAllocatedUnfairLock<TonoEnvironment?>(initialState: nil)

    public init(storage: any TonoEnvironmentStorage) {
        self.storage = storage
    }

    public var current: TonoEnvironment {
        if let cached = lock.withLock({ $0 }) { return cached }
        let value = TonoEnvironment.stored(storage.load())
        lock.withLock { if $0 == nil { $0 = value } }
        return value
    }

    /// Persists first, then publishes. Returns the value now in force.
    @discardableResult
    public func select(_ environment: TonoEnvironment) -> TonoEnvironment {
        storage.save(environment.storedValue)
        lock.withLock { $0 = environment }
        return environment
    }

    /// Test seam: forget the cached value so `storage` is read again.
    public func reload() {
        lock.withLock { $0 = nil }
    }
}
