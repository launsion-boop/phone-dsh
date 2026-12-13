// SPDX-License-Identifier: MIT
// 小智接入: keeps the phone's outbound connection to the Xiaozhi MCP access
// point. The address carries its own token, so it lives only in this device's
// Keychain and is never logged or shown whole; the on/off choice is a
// UserDefaults bool. Contract: docs/protocol-changes/PC-20261213-xiaozhi-mcp-access.md.
//
// The connection exists only while the App runs. iOS suspends it in the
// background and the Xiaozhi console then shows the agent offline; returning
// to the App reconnects at once instead of waiting out the backoff.

import Foundation
import Observation
import PhoneDSHBot
import Security
import UIKit

@MainActor
@Observable
final class XiaozhiAccessService {
    static let shared = XiaozhiAccessService()

    static let enabledKey = "phone-dsh.xiaozhi.mcp-access.enabled.v1"
    static let keychainService = "com.tono.phonedsh.xiaozhi-mcp-endpoint.v1"
    private static let keychainAccount = "endpoint"

    private(set) var endpoint: XiaozhiMCPEndpoint?
    private(set) var enabled: Bool
    private(set) var status: XiaozhiConnectionStatus = .off

    @ObservationIgnored private let defaults: UserDefaults
    @ObservationIgnored private let bridge = XiaozhiTeamBridge()
    @ObservationIgnored private var connection: XiaozhiMCPConnection?
    @ObservationIgnored private var connectedEndpoint: XiaozhiMCPEndpoint?
    @ObservationIgnored private var foregroundObserver: NSObjectProtocol?

    init(defaults: UserDefaults = .standard) {
        self.defaults = defaults
        enabled = defaults.bool(forKey: Self.enabledKey)
        endpoint = Self.readKeychain().flatMap { try? XiaozhiMCPEndpoint.parse($0) }
        foregroundObserver = NotificationCenter.default.addObserver(
            forName: UIApplication.didBecomeActiveNotification, object: nil, queue: .main
        ) { [weak self] _ in
            Task { @MainActor in await self?.connection?.retryNow() }
        }
    }

    /// Called once the Bot runtime is up, so a saved, switched-on access point
    /// reconnects at launch without opening the page.
    func activate() { reconcile() }

    /// Validates and stores a pasted address. A running connection moves to
    /// the new address.
    func save(_ raw: String) throws {
        let parsed = try XiaozhiMCPEndpoint.parse(raw)
        guard Self.writeKeychain(parsed.url.absoluteString) else {
            throw XiaozhiAccessError.keychain
        }
        endpoint = parsed
        reconcile()
    }

    /// Forgets the address and turns the connection off.
    func remove() {
        Self.deleteKeychain()
        endpoint = nil
        setEnabled(false)
    }

    func setEnabled(_ on: Bool) {
        enabled = on
        defaults.set(on, forKey: Self.enabledKey)
        reconcile()
    }

    func retryNow() {
        Task { await connection?.retryNow() }
    }

    private func reconcile() {
        let wanted = enabled ? endpoint : nil
        guard wanted != connectedEndpoint || (wanted != nil && connection == nil) else { return }
        if let old = connection {
            connection = nil
            Task { await old.stop() }
        }
        connectedEndpoint = wanted
        guard let wanted else {
            status = .off
            return
        }
        let version = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String
        let server = XiaozhiMCPServer(port: bridge, serverName: "DSH Bot", serverVersion: version ?? "1.0")
        let connection = XiaozhiMCPConnection(
            endpoint: wanted, server: server,
            makeSocket: { URLSessionXiaozhiSocket(url: $0) },
            onStatus: { [weak self] status in
                Task { @MainActor in
                    guard let self, self.connectedEndpoint == wanted else { return }
                    self.status = status
                }
            })
        self.connection = connection
        status = .connecting
        Task { await connection.start() }
    }

    // MARK: Keychain

    private static var query: [String: Any] {
        [kSecClass as String: kSecClassGenericPassword,
         kSecAttrService as String: keychainService,
         kSecAttrAccount as String: keychainAccount]
    }

    private static func readKeychain() -> String? {
        var read = query
        read[kSecReturnData as String] = true
        read[kSecMatchLimit as String] = kSecMatchLimitOne
        var item: CFTypeRef?
        guard SecItemCopyMatching(read as CFDictionary, &item) == errSecSuccess,
              let data = item as? Data else { return nil }
        return String(data: data, encoding: .utf8)
    }

    private static func writeKeychain(_ value: String) -> Bool {
        SecItemDelete(query as CFDictionary)
        var add = query
        add[kSecValueData as String] = Data(value.utf8)
        // Reconnecting after a background wake must not need the device unlocked.
        add[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        return SecItemAdd(add as CFDictionary, nil) == errSecSuccess
    }

    private static func deleteKeychain() {
        SecItemDelete(query as CFDictionary)
    }
}

enum XiaozhiAccessError: Error, LocalizedError {
    case keychain

    var errorDescription: String? {
        switch self {
        case .keychain: return NativeText("没能保存地址，请再试一次。", "Couldn't save the address. Try again.")
        }
    }
}

/// URLSession WebSocket for the access point. `open` resumes the task and
/// waits for `didOpenWithProtocol` from `URLSessionWebSocketDelegate`, so
/// "online" means the HTTP 101 upgrade handshake really succeeded without
/// blocking on a Ping frame before the receive loop starts; a refused
/// handshake reports its HTTP status (401/403: the address expired or was
/// regenerated in the console).
final class URLSessionXiaozhiSocket: NSObject, XiaozhiWebSocket, URLSessionWebSocketDelegate, @unchecked Sendable {
    private static let handshakeTimeout: TimeInterval = 20

    private var session: URLSession!
    private var task: URLSessionWebSocketTask!
    private let openLock = NSLock()
    private var openContinuation: CheckedContinuation<Void, Error>?
    private var openResult: Result<Void, Error>?

    init(url: URL) {
        super.init()
        let configuration = URLSessionConfiguration.default
        configuration.waitsForConnectivity = false
        configuration.timeoutIntervalForRequest = Self.handshakeTimeout
        session = URLSession(configuration: configuration, delegate: self, delegateQueue: nil)
        task = session.webSocketTask(with: url)
        task.maximumMessageSize = 4 * 1024 * 1024
    }

    deinit { close() }

    private func finishOpen(_ result: Result<Void, Error>) {
        openLock.lock()
        let cont = openContinuation
        openContinuation = nil
        if openResult == nil { openResult = result }
        openLock.unlock()
        cont?.resume(with: result)
    }

    func urlSession(_ session: URLSession, webSocketTask: URLSessionWebSocketTask, didOpenWithProtocol protocol: String?) {
        finishOpen(.success(()))
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        let err = error ?? XiaozhiWebSocketError.closed
        finishOpen(.failure(mapped(err)))
    }

    func open() async throws {
        task.resume()
        let task = self.task!
        try await withThrowingTaskGroup(of: Void.self) { group in
            group.addTask {
                try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
                    self.openLock.lock()
                    if let existing = self.openResult {
                        self.openLock.unlock()
                        continuation.resume(with: existing)
                    } else {
                        self.openContinuation = continuation
                        self.openLock.unlock()
                    }
                }
            }
            group.addTask {
                try await Task.sleep(nanoseconds: UInt64(Self.handshakeTimeout * 1_000_000_000))
                task.cancel(with: .abnormalClosure, reason: nil)
                self.finishOpen(.failure(URLError(.timedOut)))
                throw URLError(.timedOut)
            }
            defer { group.cancelAll() }
            _ = try await group.next()
        }
    }

    func receive() async throws -> String {
        do {
            switch try await task.receive() {
            case .string(let text): return text
            case .data(let data): return String(decoding: data, as: UTF8.self)
            @unknown default: return ""
            }
        } catch {
            throw mapped(error)
        }
    }

    func send(_ text: String) async throws {
        try await task.send(.string(text))
    }

    /// A ping that gets no pong within ``handshakeTimeout`` cancels the task,
    /// so a half-dead connection fails `receive` and the loop dials again.
    func ping() async throws {
        let task = self.task!
        try await withThrowingTaskGroup(of: Void.self) { group in
            group.addTask {
                try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
                    task.sendPing { error in
                        if let error { continuation.resume(throwing: error) } else { continuation.resume() }
                    }
                }
            }
            group.addTask {
                try await Task.sleep(nanoseconds: UInt64(Self.handshakeTimeout * 1_000_000_000))
                // Cancelling the task completes the pending ping with an error,
                // so the group can finish.
                task.cancel(with: .abnormalClosure, reason: nil)
                throw URLError(.timedOut)
            }
            defer { group.cancelAll() }
            _ = try await group.next()
        }
    }

    func close() {
        task.cancel(with: .goingAway, reason: nil)
        session.invalidateAndCancel()
    }

    private func mapped(_ error: Error) -> Error {
        if let response = task.response as? HTTPURLResponse, response.statusCode != 101 {
            return XiaozhiWebSocketError.rejected(status: response.statusCode)
        }
        return error
    }
}
