// SPDX-License-Identifier: MIT
// Stock Metalio E-Ink (v2.0.89+) Wi-Fi / AP Web File Transfer & open-device LAN client.
// Speaks the unmodified firmware's `ap_transfer.cc` HTTP/WebSocket protocol on port 80
// (no firmware changes required) to probe SD storage, list/install/remove ELF apps under
// `/metalio/e-ink/apps/<name>/`.
import CryptoKit
import Foundation
import PhoneDSHBot
import PhoneDSHLAN
import Observation
import UIKit

struct MetalioTransferError: LocalizedError, Equatable {
    enum Kind: Sendable, Equatable {
        case general
        case notConnected
        case unauthorized
        case tlsPinMismatch
        case busy
        case cancelled
    }

    var message: String
    var kind: Kind
    init(_ message: String, kind: Kind = .general) {
        self.message = message
        self.kind = kind
    }
    var errorDescription: String? { message }
}

/// Pure HTTP + WebSocket client for stock Metalio v2.0.89 `ap_transfer.cc` (port 80).
/// Always invalidates its ephemeral `URLSession` via `invalidate()` / `deinit` to avoid socket leaks.
final class MetalioTransferClient: Sendable {
    private static let maxHTTPResponseBytes = 1_048_576
    private static let wsReadyTimeoutSeconds: TimeInterval = 15
    private static let wsDoneTimeoutSeconds: TimeInterval = 30
    private static let wsMaxControlEvents = 256

    let host: String
    private let session: URLSession

    init(host: String) {
        self.host = host
        let cfg = URLSessionConfiguration.ephemeral
        cfg.timeoutIntervalForRequest = 15
        cfg.timeoutIntervalForResource = 60
        cfg.waitsForConnectivity = false
        cfg.httpShouldSetCookies = false
        cfg.urlCredentialStorage = nil
        cfg.requestCachePolicy = .reloadIgnoringLocalCacheData
        self.session = URLSession(configuration: cfg)
    }

    deinit {
        session.invalidateAndCancel()
    }

    func invalidate() {
        session.invalidateAndCancel()
    }

    func finishAndInvalidate() {
        session.finishTasksAndInvalidate()
    }

    private func url(path: String, queryItems: [URLQueryItem] = []) throws -> URL {
        var c = URLComponents()
        c.scheme = "http"
        c.host = host
        c.path = path
        if !queryItems.isEmpty { c.queryItems = queryItems }
        guard let url = c.url else {
            throw MetalioTransferError("无法构造设备地址：\(host)\(path)")
        }
        return url
    }

    /// `GET /api/storage` → `{mounted, total, free}`.
    func probeStorage() async throws -> (mounted: Bool, total: UInt64, free: UInt64) {
        let req = URLRequest(url: try url(path: "/api/storage"))
        let (data, resp) = try await performHTTP(req)
        guard let http = resp as? HTTPURLResponse, (200...299).contains(http.statusCode) else {
            throw MetalioTransferError("设备未响应存储查询，请确认墨水屏正处于「传输」页")
        }
        guard let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            throw MetalioTransferError("设备返回了非预期的存储信息")
        }
        let mounted = (obj["mounted"] as? Bool) ?? false
        let total = (obj["total"] as? NSNumber)?.uint64Value ?? 0
        let free = (obj["free"] as? NSNumber)?.uint64Value ?? 0
        return (mounted, total, free)
    }

    /// `GET /api/files?path=<dir>` → `{truncated, items:[{name, dir, size}]}`.
    /// Returns empty list when directory does not exist (HTTP 404).
    func listFiles(path: String) async throws -> [MetalioInstalledApp] {
        let req = URLRequest(url: try url(path: "/api/files", queryItems: [URLQueryItem(name: "path", value: path)]))
        let (data, resp) = try await performHTTP(req)
        guard let http = resp as? HTTPURLResponse else {
            throw MetalioTransferError("无法读取设备目录 \(path)")
        }
        if http.statusCode == 404 {
            return []
        }
        guard (200...299).contains(http.statusCode) else {
            let text = String(data: data, encoding: .utf8) ?? "HTTP \(http.statusCode)"
            throw MetalioTransferError("读取目录失败：\(text)")
        }
        guard let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let items = obj["items"] as? [[String: Any]] else {
            throw MetalioTransferError("设备返回的目录 JSON 无效")
        }
        return items.compactMap { entry in
            guard let name = entry["name"] as? String, !name.isEmpty else { return nil }
            let isDir = (entry["dir"] as? Bool) ?? false
            let size = (entry["size"] as? NSNumber)?.uint64Value ?? 0
            return MetalioInstalledApp(name: name, isDirectory: isDir, sizeBytes: size)
        }
    }

    func fetchSnapshot() async throws -> MetalioDeviceSnapshot {
        let storage = try await probeStorage()
        guard storage.mounted else {
            throw MetalioTransferError("Metalio 未挂载 microSD 卡，请先插卡并退出 U 盘模式")
        }
        let entries = try await listFiles(path: "/metalio/e-ink/apps")
        let apps = entries.filter(\.isDirectory)
        return MetalioDeviceSnapshot(
            host: host,
            sdMounted: true,
            totalBytes: storage.total,
            freeBytes: storage.free,
            apps: apps
        )
    }

    /// `POST /mkdir` (`path=<parent>&name=<dirName>`). Tolerates existing directory.
    func ensureDirectory(parent: String, name: String) async throws {
        try Task.checkCancellation()
        let existing = (try? await listFiles(path: parent)) ?? []
        try Task.checkCancellation()
        if existing.contains(where: { $0.isDirectory && $0.name.caseInsensitiveCompare(name) == .orderedSame }) {
            return
        }
        var req = URLRequest(url: try url(path: "/mkdir"))
        req.httpMethod = "POST"
        req.setValue("application/x-www-form-urlencoded; charset=utf-8", forHTTPHeaderField: "Content-Type")
        req.httpBody = Self.formEncode([("path", parent), ("name", name)])
        let (data, resp) = try await performHTTP(req)
        guard let http = resp as? HTTPURLResponse else {
            throw MetalioTransferError("创建目录 \(parent)/\(name) 失败")
        }
        if (200...299).contains(http.statusCode) { return }
        try Task.checkCancellation()
        let checkAfter = (try? await listFiles(path: parent)) ?? []
        try Task.checkCancellation()
        if checkAfter.contains(where: { $0.isDirectory && $0.name.caseInsensitiveCompare(name) == .orderedSame }) {
            return
        }
        let msg = String(data: data, encoding: .utf8) ?? "HTTP \(http.statusCode)"
        throw MetalioTransferError("创建目录 \(name) 失败：\(msg)")
    }

    /// `POST /delete` (`path=<target>&recursive=1`).
    func deletePath(_ path: String, recursive: Bool = true) async throws -> Int {
        var req = URLRequest(url: try url(path: "/delete"))
        req.httpMethod = "POST"
        req.setValue("application/x-www-form-urlencoded; charset=utf-8", forHTTPHeaderField: "Content-Type")
        req.httpBody = Self.formEncode([("path", path), ("recursive", recursive ? "1" : "0")])
        let (data, resp) = try await performHTTP(req)
        guard let http = resp as? HTTPURLResponse, (200...299).contains(http.statusCode) else {
            let msg = String(data: data, encoding: .utf8) ?? "删除失败"
            throw MetalioTransferError("删除失败：\(msg)")
        }
        if let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any] {
            let err = (obj["error"] as? String) ?? ""
            if !err.isEmpty {
                throw MetalioTransferError("删除未完全完成：\(err)")
            }
            return (obj["deleted"] as? NSNumber)?.intValue ?? 0
        }
        return 1
    }

    /// Streams one file via stock `WS ws://<host>/ws/upload` (`encoding: "identity"`).
    /// Enforces per-step receive timeouts, upload ID matching, bounded control-event loops,
    /// and clean WebSocket teardown on cancellation or error.
    func uploadFile(directory: String, fileName: String, data: Data, replace: Bool = true) async throws {
        try Task.checkCancellation()
        var c = URLComponents()
        c.scheme = "ws"
        c.host = host
        c.path = "/ws/upload"
        guard let wsURL = c.url else {
            throw MetalioTransferError("无法构造上传地址")
        }
        let task = session.webSocketTask(with: wsURL)
        task.resume()

        try await withTaskCancellationHandler {
            var completed = false
            defer {
                if completed {
                    task.cancel(with: .normalClosure, reason: nil)
                } else {
                    task.cancel(with: .goingAway, reason: nil)
                }
            }

            let uploadID = "pdsh-\(UUID().uuidString.prefix(12).lowercased())"
            let startPayload: [String: Any] = [
                "op": "start",
                "id": uploadID,
                "path": directory,
                "name": fileName,
                "size": data.count,
                "replace": replace,
                "encoding": "identity",
            ]
            let startBytes = try JSONSerialization.data(withJSONObject: startPayload)
            guard let startText = String(data: startBytes, encoding: .utf8) else {
                throw MetalioTransferError("无法编码上传握手")
            }
            try await sendWebSocketMessage(task, .string(startText), context: "发送上传握手")

            var chunkSize = 4096
            var readyEventCount = 0
            while true {
                try Task.checkCancellation()
                readyEventCount += 1
                guard readyEventCount <= Self.wsMaxControlEvents else {
                    throw MetalioTransferError("设备未按协议返回上传就绪信号（ready）")
                }
                let msg = try await receiveJSON(
                    task,
                    timeoutSeconds: Self.wsReadyTimeoutSeconds,
                    timeoutContext: "等待设备准备接收「\(fileName)」"
                )
                if let msgID = msg["id"] as? String, !msgID.isEmpty, msgID != uploadID {
                    continue
                }
                let event = (msg["event"] as? String) ?? ""
                let state = (msg["state"] as? String) ?? ""
                if event == "error" || state == "failed" || state == "cancelled" {
                    let err = (msg["error"] as? String) ?? "设备拒绝上传"
                    throw MetalioTransferError(err)
                }
                if event == "ready" {
                    if let negotiated = (msg["chunk"] as? NSNumber)?.intValue, negotiated >= 512, negotiated <= 32768 {
                        chunkSize = negotiated
                    }
                    break
                }
            }

            var offset = 0
            while offset < data.count {
                try Task.checkCancellation()
                let end = min(offset + chunkSize, data.count)
                let slice = data.subdata(in: offset..<end)
                try await sendWebSocketMessage(task, .data(slice), context: "上传文件分片")
                offset = end
            }

            try Task.checkCancellation()
            let finishPayload: [String: Any] = ["op": "finish", "id": uploadID]
            let finishBytes = try JSONSerialization.data(withJSONObject: finishPayload)
            guard let finishText = String(data: finishBytes, encoding: .utf8) else {
                throw MetalioTransferError("无法编码上传结束帧")
            }
            try await sendWebSocketMessage(task, .string(finishText), context: "发送上传结束信号")

            var finishEventCount = 0
            while true {
                try Task.checkCancellation()
                finishEventCount += 1
                guard finishEventCount <= Self.wsMaxControlEvents else {
                    throw MetalioTransferError("设备未按协议返回文件写入完成信号（done）")
                }
                let msg = try await receiveJSON(
                    task,
                    timeoutSeconds: Self.wsDoneTimeoutSeconds,
                    timeoutContext: "等待设备提交「\(fileName)」"
                )
                if let msgID = msg["id"] as? String, !msgID.isEmpty, msgID != uploadID {
                    continue
                }
                let event = (msg["event"] as? String) ?? ""
                let state = (msg["state"] as? String) ?? ""
                if event == "error" || state == "failed" || state == "cancelled" {
                    let err = (msg["error"] as? String) ?? "文件写入失败"
                    throw MetalioTransferError(err)
                }
                if event == "done" || state == "done" {
                    completed = true
                    return
                }
            }
        } onCancel: {
            task.cancel(with: .goingAway, reason: nil)
        }
    }

    /// Installs a compiled ELF app + stock v2.0.89 `manifest.json` under `/metalio/e-ink/apps/<name>/`.
    func installApp(
        elfData: Data,
        elfSha256: String,
        iconXzic: Data,
        appId: String,
        name: String,
        nameEn: String,
        version: String,
        description: String
    ) async throws {
        guard !elfData.isEmpty else {
            throw MetalioTransferError("ELF 编译产物为空，无法安装")
        }
        try Task.checkCancellation()
        try await ensureDirectory(parent: "/", name: "metalio")
        try await ensureDirectory(parent: "/metalio", name: "e-ink")
        try await ensureDirectory(parent: "/metalio/e-ink", name: "apps")
        try await ensureDirectory(parent: "/metalio/e-ink/apps", name: name)

        let appDir = "/metalio/e-ink/apps/\(name)"
        let elfFileName = "\(name).elf"
        try await uploadFile(directory: appDir, fileName: elfFileName, data: elfData, replace: true)

        let manifestID = String(elfSha256.prefix(32))
        var manifest: [String: Any] = [
            "id": manifestID,
            "appId": appId,
            "installedName": name,
            "name": name,
            "nameEn": nameEn,
            "description": description,
            "descriptionEn": description,
            "summary": description,
            "summaryEn": description,
            "category": "工具",
            "categoryEn": "Tools",
            "languages": "zh,en",
            "provider": "Phone DSH",
            "version": version,
            "sha256": elfSha256,
            "target": "esp32s31",
            "abiVersion": 1,
            "size": elfData.count,
        ]
        if iconXzic.count == 2064 {
            let b64 = iconXzic.base64EncodedString()
            if b64.count == 2752 {
                manifest["icon"] = b64
            }
        }
        let manifestData = try JSONSerialization.data(withJSONObject: manifest, options: [.sortedKeys])
        try await uploadFile(directory: appDir, fileName: "manifest.json", data: manifestData, replace: true)
    }

    private func sendWebSocketMessage(
        _ task: URLSessionWebSocketTask,
        _ message: URLSessionWebSocketTask.Message,
        context: String
    ) async throws {
        try Task.checkCancellation()
        do {
            try await task.send(message)
        } catch {
            if error is CancellationError || Task.isCancelled {
                throw CancellationError()
            }
            throw MetalioTransferError("\(context)失败：\(error.localizedDescription)")
        }
    }

    private func receiveJSON(
        _ task: URLSessionWebSocketTask,
        timeoutSeconds: TimeInterval,
        timeoutContext: String
    ) async throws -> [String: Any] {
        try Task.checkCancellation()
        final class TimeoutFlag: @unchecked Sendable {
            private let lock = NSLock()
            private var _timedOut = false
            var timedOut: Bool { lock.withLock { _timedOut } }
            func markTimedOut() { lock.withLock { _timedOut = true } }
        }
        let flag = TimeoutFlag()
        let watchdog = Task {
            let ns = UInt64(max(0.1, timeoutSeconds) * 1_000_000_000)
            try? await Task.sleep(nanoseconds: ns)
            guard !Task.isCancelled else { return }
            flag.markTimedOut()
            task.cancel(with: .goingAway, reason: nil)
        }
        defer { watchdog.cancel() }

        do {
            let message = try await task.receive()
            let rawData: Data
            switch message {
            case .string(let text): rawData = Data(text.utf8)
            case .data(let d): rawData = d
            @unknown default:
                throw MetalioTransferError("收到未知 WebSocket 帧")
            }
            guard let obj = try? JSONSerialization.jsonObject(with: rawData) as? [String: Any] else {
                throw MetalioTransferError("设备返回了非 JSON 上传状态")
            }
            return obj
        } catch let err as MetalioTransferError {
            throw err
        } catch {
            if flag.timedOut {
                throw MetalioTransferError("\(timeoutContext)超时，请确认 Metalio 仍处于「传输」页且网络正常")
            }
            if error is CancellationError || Task.isCancelled {
                throw CancellationError()
            }
            throw MetalioTransferError("\(timeoutContext)中断：\(error.localizedDescription)")
        }
    }

    private func performHTTP(_ request: URLRequest) async throws -> (Data, URLResponse) {
        try Task.checkCancellation()
        do {
            let (bytes, response) = try await session.bytes(for: request)
            if response.expectedContentLength > Int64(Self.maxHTTPResponseBytes) {
                throw MetalioTransferError("设备返回数据过大（超过 \(Self.maxHTTPResponseBytes) 字节上限）")
            }
            var data = Data()
            if response.expectedContentLength > 0 {
                data.reserveCapacity(min(Int(response.expectedContentLength), Self.maxHTTPResponseBytes))
            }
            for try await byte in bytes {
                if data.count >= Self.maxHTTPResponseBytes {
                    throw MetalioTransferError("设备返回数据过大（超过 \(Self.maxHTTPResponseBytes) 字节上限）")
                }
                data.append(byte)
            }
            return (data, response)
        } catch let err as MetalioTransferError {
            throw err
        } catch {
            if error is CancellationError || (Task.isCancelled && (error as? URLError)?.code == .cancelled) {
                throw CancellationError()
            }
            throw MetalioTransferError("无法连接 Metalio（\(host)）：\(error.localizedDescription)")
        }
    }

    private static func formEncode(_ pairs: [(String, String)]) -> Data {
        var allowed = CharacterSet.alphanumerics
        allowed.insert(charactersIn: "-._~")
        let body = pairs.map { key, value in
            let k = key.addingPercentEncoding(withAllowedCharacters: allowed) ?? key
            let v = value.addingPercentEncoding(withAllowedCharacters: allowed) ?? value
            return "\(k)=\(v)"
        }.joined(separator: "&")
        return Data(body.utf8)
    }
}

/// Shared observable state for Metalio E-Ink 4 Plus connections, supporting BOTH
/// `open-device-v1` pinned LAN HTTPS + MCP and stock unmodified v2.0.89 HTTP/WS transfer.
@MainActor @Observable final class MetalioTransferModel {
    static let shared = MetalioTransferModel()
    static let defaultDeviceName = "Metalio E-Ink"

    enum ConnectionMode: Equatable, Sendable {
        case stock(host: String)
        case openDevice(url: String, host: String)

        var host: String {
            switch self {
            case .stock(let host): return host
            case .openDevice(_, let host): return host
            }
        }

        var transport: MetalioTransportMode {
            switch self {
            case .stock: return .stock
            case .openDevice: return .openDevice
            }
        }

        var openDeviceURL: String? {
            if case .openDevice(let url, _) = self { return url }
            return nil
        }
    }

    private static let lastHostKey = "pdsh.metalio.last_host.v1"
    private static let lastModeKey = "pdsh.metalio.last_mode.v1"
    private static let lastOpenDeviceURLKey = "pdsh.metalio.last_open_device_url.v1"
    private static let deviceURLsByIDKey = "pdsh.metalio.device_urls.v1"

    private let openDeviceClient: MetalioOpenDeviceClient
    private var connectGeneration: UInt64 = 0
    private var activeConnectCount: Int = 0
    private var mutatingDevice: Bool = false
    private var botActivityStack: [(id: UInt64, text: String)] = []
    private var nextBotActivityID: UInt64 = 0
    private var pairingTask: Task<Bool, Never>?
    private var pairingGeneration: UInt64 = 0

    var hostInput: String = ""
    private(set) var activeMode: ConnectionMode?
    private(set) var openDeviceMeta: MetalioOpenDeviceMeta?
    private(set) var snapshot: MetalioDeviceSnapshot?
    private(set) var connecting = false
    private(set) var errorText = ""
    private(set) var activePairing: MetalioLanPairingSession?
    private(set) var pairingStatusText: String = ""
    private(set) var enrollmentRevision: Int = 0
    var botActivityText: String?

    var isPairing: Bool {
        activePairing != nil || !pairingStatusText.isEmpty || pairingTask != nil
    }

    func hasEnrolledCredentials(forURL url: String) -> Bool {
        openDeviceClient.hasEnrolledCredentials(forURL: url)
    }

    @discardableResult
    func beginBotActivity(_ text: String) -> UInt64 {
        nextBotActivityID &+= 1
        let id = nextBotActivityID
        botActivityStack.append((id: id, text: text))
        botActivityText = text
        return id
    }

    func endBotActivity(_ id: UInt64) {
        botActivityStack.removeAll { $0.id == id }
        botActivityText = botActivityStack.last?.text
    }

    private func beginConnectAttempt() -> UInt64 {
        connectGeneration &+= 1
        activeConnectCount += 1
        connecting = true
        errorText = ""
        return connectGeneration
    }

    private func endConnectAttempt() {
        activeConnectCount = max(0, activeConnectCount - 1)
        connecting = activeConnectCount > 0
    }

    private func clearStaleOpenDeviceStateIfMatching(urlString: String) {
        let targetEndpoint = LANGrantTrigger.endpoint(forURL: urlString)
        if case .openDevice(let activeURL, _) = activeMode {
            let matches = (activeURL == urlString)
                || (targetEndpoint != nil && LANGrantTrigger.endpoint(forURL: activeURL) == targetEndpoint)
            if matches {
                activeMode = nil
                snapshot = nil
                openDeviceMeta = nil
            }
        }
    }

    private func restoreOrForgetEnrollment(
        urlString: String,
        previousEntry: LANCertificatePinEntry?,
        previousToken: String?
    ) {
        if let previousEntry, let previousToken,
           let restoredBundle = try? OpenDeviceEnrollmentBundle(
               url: previousEntry.url,
               pinStrings: previousEntry.pins.map(\.value),
               token: previousToken
           ) {
            _ = try? openDeviceClient.lanClient.enroll(bundle: restoredBundle)
        } else {
            openDeviceClient.forget(url: urlString)
        }
        enrollmentRevision &+= 1
    }

    var activeHost: String? { activeMode?.host }
    var activeTransport: MetalioTransportMode? { activeMode?.transport }
    var activeOpenDeviceURL: String? { activeMode?.openDeviceURL }

    var lastHost: String {
        get { UserDefaults.standard.string(forKey: Self.lastHostKey) ?? "" }
        set { UserDefaults.standard.set(newValue, forKey: Self.lastHostKey) }
    }

    var lastOpenDeviceURL: String {
        get { UserDefaults.standard.string(forKey: Self.lastOpenDeviceURLKey) ?? "" }
        set { UserDefaults.standard.set(newValue, forKey: Self.lastOpenDeviceURLKey) }
    }

    var lastMode: MetalioTransportMode {
        get {
            guard let raw = UserDefaults.standard.string(forKey: Self.lastModeKey),
                  let mode = MetalioTransportMode(rawValue: raw) else {
                return .stock
            }
            return mode
        }
        set { UserDefaults.standard.set(newValue.rawValue, forKey: Self.lastModeKey) }
    }

    /// Persisted mapping from `device.meta.device_id` (lowercased UUID) -> enrolled Open-Device URL
    /// so multi-Metalio and UUID-keyed bindings reconnect to their exact pinned HTTPS endpoint (#290).
    var deviceURLsByID: [String: String] {
        get {
            (UserDefaults.standard.dictionary(forKey: Self.deviceURLsByIDKey) as? [String: String]) ?? [:]
        }
        set {
            if newValue.isEmpty {
                UserDefaults.standard.removeObject(forKey: Self.deviceURLsByIDKey)
            } else {
                UserDefaults.standard.set(newValue, forKey: Self.deviceURLsByIDKey)
            }
        }
    }

    func enrolledOpenDeviceURLsWithTokens() -> [String] {
        openDeviceClient.pinStore.allEntries().compactMap { entry in
            openDeviceClient.storedToken(forURL: entry.url) != nil ? entry.url : nil
        }
    }

    func enrolledURL(forCandidateHost host: String?, port: Int?) -> String? {
        guard let rawHost = host?.trimmingCharacters(in: .whitespacesAndNewlines), !rawHost.isEmpty else {
            return nil
        }
        let portPart = (port ?? 443)
        let candidateURL = portPart == 443 ? "https://\(rawHost)/mcp" : "https://\(rawHost):\(portPart)/mcp"
        if openDeviceClient.hasEnrolledCredentials(forURL: candidateURL) {
            return candidateURL
        }
        if let entry = openDeviceClient.enrolledEntry(forHost: rawHost),
           openDeviceClient.storedToken(forURL: entry.url) != nil {
            return entry.url
        }
        return nil
    }

    func endpointURL(forDeviceID deviceID: String?) -> String? {
        let target = MetalioAppBinding.resolveReconnectTarget(
            requestedTarget: nil,
            deviceID: deviceID,
            knownDeviceURLs: deviceURLsByID,
            enrolledURLs: enrolledOpenDeviceURLsWithTokens(),
            lastOpenDeviceURL: lastOpenDeviceURL,
            lastHost: lastHost,
            lastMode: lastMode
        )
        if case .openDeviceURL(let url) = target {
            return url
        }
        return nil
    }

    func displayHost(forDeviceID deviceID: String?) -> String {
        MetalioAppBinding.displayHostForBoundUnit(
            unitDeviceID: deviceID,
            activeHost: activeHost,
            activeDeviceID: openDeviceMeta?.deviceId,
            lastHost: lastHost,
            knownDeviceURLs: deviceURLsByID,
            enrolledURLs: enrolledOpenDeviceURLsWithTokens()
        )
    }

    func isDeviceOnline(deviceID: String?, totalMetalioBots: Int) -> Bool {
        MetalioAppBinding.isBoundUnitOnline(
            activeHost: activeHost,
            activeOpenDeviceURL: activeOpenDeviceURL,
            activeDeviceID: openDeviceMeta?.deviceId,
            unitDeviceID: deviceID,
            knownDeviceURLs: deviceURLsByID,
            totalMetalioBots: totalMetalioBots
        )
    }

    /// All enrolled open-device entries with a stored Keychain Bearer token, active device first.
    var enrolledOpenDeviceEntries: [LANCertificatePinEntry] {
        _ = enrollmentRevision
        let activeURL = activeOpenDeviceURL
        let activeEndpoint = activeURL.flatMap { LANGrantTrigger.endpoint(forURL: $0) }
        var seen = Set<String>()
        var result: [LANCertificatePinEntry] = []
        for entry in openDeviceClient.pinStore.allEntries() {
            guard openDeviceClient.storedToken(forURL: entry.url) != nil else { continue }
            let key = "\(entry.host.lowercased()):\(entry.port)"
            guard seen.insert(key).inserted else { continue }
            result.append(entry)
        }
        return result.sorted { lhs, rhs in
            let lhsActive = (lhs.url == activeURL) || (activeEndpoint != nil && lhs.endpoint == activeEndpoint)
            let rhsActive = (rhs.url == activeURL) || (activeEndpoint != nil && rhs.endpoint == activeEndpoint)
            if lhsActive != rhsActive { return lhsActive }
            return lhs.enrolledAt > rhs.enrolledAt
        }
    }

    /// Parses a user-entered canonical `.local` LAN DNS hostname (optional `:port` or
    /// `https://<host>.local[:port]/mcp`) into a `(host, port)` pair for LAN pairing.
    /// Raw IP literals fail closed because `open-device-v1` requires a DNS SAN hostname.
    static func parseManualAddress(_ raw: String) -> (host: String, port: Int)? {
        var cleaned = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !cleaned.isEmpty else { return nil }
        if cleaned.contains("://"), let url = URL(string: cleaned), let urlHost = url.host {
            let port = url.port ?? 443
            guard (1...65535).contains(port),
                  let canonical = MetalioAppBinding.canonicalLANHostname(urlHost) else {
                return nil
            }
            return (canonical, port)
        }
        if let slash = cleaned.firstIndex(of: "/") {
            cleaned = String(cleaned[..<slash])
        }
        var hostPart = cleaned
        var port = 443
        if let colon = cleaned.lastIndex(of: ":"), cleaned.firstIndex(of: ":") == colon {
            let portStr = String(cleaned[cleaned.index(after: colon)...])
            guard let parsedPort = Int(portStr), (1...65535).contains(parsedPort) else {
                return nil
            }
            hostPart = String(cleaned[..<colon])
            port = parsedPort
        }
        guard let canonical = MetalioAppBinding.canonicalLANHostname(hostPart) else {
            return nil
        }
        return (canonical, port)
    }

    /// Currently enrolled SPKI pin entry for the active or last open-device endpoint (if any).
    var enrolledOpenDeviceEntry: LANCertificatePinEntry? {
        if let url = activeOpenDeviceURL,
           let entry = openDeviceClient.enrolledEntry(forURL: url),
           openDeviceClient.storedToken(forURL: entry.url) != nil {
            return entry
        }
        if !lastOpenDeviceURL.isEmpty,
           let entry = openDeviceClient.enrolledEntry(forURL: lastOpenDeviceURL),
           openDeviceClient.storedToken(forURL: entry.url) != nil {
            return entry
        }
        return openDeviceClient.pinStore.allEntries().first { entry in
            entry.host.lowercased().contains("metalio") && openDeviceClient.storedToken(forURL: entry.url) != nil
        }
    }

    /// Active host or last connected/enrolled host for Bot tool preconditions.
    var effectiveConnectedHost: String? {
        resolvedTarget()?.host
    }

    private init(openDeviceClient: MetalioOpenDeviceClient = .shared) {
        self.openDeviceClient = openDeviceClient
        let savedHost = UserDefaults.standard.string(forKey: Self.lastHostKey) ?? ""
        if MetalioAppBinding.isPrivateLANIPv4(savedHost) {
            hostInput = savedHost
        } else {
            hostInput = MetalioAppBinding.defaultHotspotHost
        }
    }

    // MARK: - Direct LAN Pairing (`pdsh-lan-pair-v1`, open-device.md §2.3.1)

    /// Starts the 2-step on-device tap pairing with `(host, port)`, polls `/pair/poll` every 1.2 s in a
    /// cancellable `Task`, auto-enrolls on `.approved`, connects over pinned HTTPS `/mcp`,
    /// ensures/selects the Metalio Bot, and invokes `onConnected`.
    @discardableResult
    func startLanPairing(
        host: String,
        port: Int = 443,
        clientName: String? = nil,
        onConnected: (() -> Void)? = nil
    ) async -> Bool {
        cancelLanPairing()
        pairingGeneration &+= 1
        let generation = pairingGeneration
        errorText = ""
        pairingStatusText = NativeText("正在向 \(host) 发起配对请求…", "Requesting pairing with \(host)…")

        let resolvedClientName: String = {
            let trimmed = clientName?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            if !trimmed.isEmpty { return trimmed }
            let deviceName = UIDevice.current.name.trimmingCharacters(in: .whitespacesAndNewlines)
            return deviceName.isEmpty ? "PhoneDSH" : deviceName
        }()

        let task = Task<Bool, Never> { @MainActor [weak self] in
            guard let self else { return false }
            defer {
                if self.pairingGeneration == generation {
                    self.pairingTask = nil
                }
            }
            do {
                let session = try await self.openDeviceClient.requestLanPairing(
                    host: host,
                    port: port,
                    clientName: resolvedClientName
                )
                guard !Task.isCancelled, self.pairingGeneration == generation else { return false }

                self.activePairing = session
                self.pairingStatusText = NativeText(
                    "等待墨水屏确认…",
                    "Waiting for Metalio confirmation…"
                )

                let deadline = Date().addingTimeInterval(TimeInterval(max(15, session.expiresIn)) + 5)
                var consecutiveTransientErrors = 0

                while !Task.isCancelled && self.pairingGeneration == generation {
                    try await Task.sleep(for: .milliseconds(1200))
                    guard !Task.isCancelled, self.pairingGeneration == generation else { return false }

                    let outcome: MetalioLanPairingPollOutcome
                    do {
                        outcome = try await self.openDeviceClient.pollLanPairing(session)
                        consecutiveTransientErrors = 0
                    } catch is CancellationError {
                        throw CancellationError()
                    } catch let err as MetalioTransferError {
                        if err.kind == .tlsPinMismatch || err.kind == .unauthorized {
                            throw err
                        }
                        consecutiveTransientErrors += 1
                        if consecutiveTransientErrors >= 3 || Date() >= deadline {
                            throw err
                        }
                        continue
                    } catch {
                        consecutiveTransientErrors += 1
                        if consecutiveTransientErrors >= 3 || Date() >= deadline {
                            throw error
                        }
                        continue
                    }

                    guard !Task.isCancelled, self.pairingGeneration == generation else { return false }

                    switch outcome {
                    case .pending:
                        if Date() >= deadline {
                            self.activePairing = nil
                            self.pairingStatusText = ""
                            self.errorText = NativeText(
                                "配对等待超时，请在墨水屏确认后重试",
                                "Pairing timed out. Please try again."
                            )
                            return false
                        }

                    case .denied:
                        self.activePairing = nil
                        self.pairingStatusText = ""
                        self.errorText = NativeText(
                            "已在墨水屏上拒绝本次配对请求",
                            "Pairing request was declined on Metalio"
                        )
                        return false

                    case .expired:
                        self.activePairing = nil
                        self.pairingStatusText = ""
                        self.errorText = NativeText(
                            "配对请求已过期，请重新配对",
                            "Pairing request expired. Please try again."
                        )
                        return false

                    case .approved(let bundle):
                        self.pairingStatusText = NativeText(
                            "已获允许，正在建立加密连接…",
                            "Approved — establishing pinned HTTPS connection…"
                        )
                        let snap = try await self.connectOpenDevice(bundle: bundle)
                        guard !Task.isCancelled, self.pairingGeneration == generation else { return false }

                        let label = self.openDeviceMeta?.title
                        let deviceID = self.openDeviceMeta?.deviceId
                        if let botID = await DeviceBotRegistry.shared.ensureMetalioBot(
                            host: snap.host,
                            deviceID: deviceID,
                            label: label
                        ) {
                            await ChatModel.shared.botRuntime?.rosterModel.select(botID)
                        }
                        self.activePairing = nil
                        self.pairingStatusText = ""
                        self.errorText = ""
                        return true
                    }
                }
                return false
            } catch is CancellationError {
                if self.pairingGeneration == generation {
                    self.activePairing = nil
                    self.pairingStatusText = ""
                }
                return false
            } catch let err as MetalioTransferError {
                if self.pairingGeneration == generation {
                    self.activePairing = nil
                    self.pairingStatusText = ""
                    self.errorText = err.message
                }
                return false
            } catch {
                if self.pairingGeneration == generation {
                    self.activePairing = nil
                    self.pairingStatusText = ""
                    self.errorText = error.localizedDescription
                }
                return false
            }
        }

        pairingTask = task
        let succeeded = await withTaskCancellationHandler {
            await task.value
        } onCancel: {
            task.cancel()
        }
        if succeeded {
            onConnected?()
        }
        return succeeded
    }

    /// Cancels any active LAN pairing request or polling loop immediately.
    func cancelLanPairing() {
        pairingGeneration &+= 1
        pairingTask?.cancel()
        pairingTask = nil
        activePairing = nil
        pairingStatusText = ""
    }

    // MARK: - Open-Device v1 Pinned LAN HTTPS

    /// Enrolls a `pdsh-enroll-v1` JSON bundle (SPKI pins -> `LANCertificatePinStore`,
    /// Bearer token -> Keychain) and connects over strict pinned LAN HTTPS `/mcp`.
    func connectOpenDevice(enrollmentJson: String) async throws -> MetalioDeviceSnapshot {
        let trimmed = enrollmentJson.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let parsed = try? OpenDeviceEnrollmentBundle.parse(trimmed) else {
            let err = MetalioTransferError("注册包格式无效：请提供合法的 pdsh-enroll-v1 JSON（v=1、https://H[:port]/mcp、1–2 个 sha256/ SPKI 指纹与 32–128 字符 token）")
            errorText = err.message
            throw err
        }
        let bundle = MetalioEnrollmentBundle(
            version: parsed.version,
            url: parsed.url,
            host: parsed.host,
            port: parsed.port,
            pins: parsed.pinStrings,
            token: parsed.token
        )
        return try await connectOpenDevice(bundle: bundle)
    }

    func connectOpenDevice(bundle: MetalioEnrollmentBundle) async throws -> MetalioDeviceSnapshot {
        let generation = beginConnectAttempt()
        defer { endConnectAttempt() }

        let previousEntry = openDeviceClient.enrolledEntry(forURL: bundle.url)
        let previousToken = openDeviceClient.storedToken(forURL: bundle.url)
        var didEnrollNewCredentials = false
        do {
            try openDeviceClient.enroll(bundle: bundle)
            didEnrollNewCredentials = true
            enrollmentRevision &+= 1
            return try await probeOpenDeviceLocked(urlString: bundle.url, token: bundle.token, generation: generation)
        } catch is CancellationError {
            if didEnrollNewCredentials && generation == connectGeneration {
                restoreOrForgetEnrollment(urlString: bundle.url, previousEntry: previousEntry, previousToken: previousToken)
            }
            throw CancellationError()
        } catch let err as MetalioTransferError {
            if generation == connectGeneration {
                if didEnrollNewCredentials && (err.kind == .unauthorized || err.kind == .tlsPinMismatch) {
                    restoreOrForgetEnrollment(urlString: bundle.url, previousEntry: previousEntry, previousToken: previousToken)
                    clearStaleOpenDeviceStateIfMatching(urlString: bundle.url)
                }
                errorText = err.message
            }
            throw err
        } catch {
            let err = MetalioTransferError(error.localizedDescription)
            if generation == connectGeneration {
                errorText = err.message
            }
            throw err
        }
    }

    /// Reconnects to a previously enrolled open-device endpoint using stored SPKI pins + Keychain token.
    func connectEnrolledOpenDevice(urlString: String) async throws -> MetalioDeviceSnapshot {
        let generation = beginConnectAttempt()
        defer { endConnectAttempt() }
        do {
            guard let token = openDeviceClient.storedToken(forURL: urlString) else {
                clearStaleOpenDeviceStateIfMatching(urlString: urlString)
                throw MetalioTransferError(
                    NativeText("未找到该设备的访问凭证，请在连接页重新配对", "Saved credentials not found. Please pair again on the connection page."),
                    kind: .unauthorized
                )
            }
            return try await probeOpenDeviceLocked(urlString: urlString, token: token, generation: generation)
        } catch is CancellationError {
            throw CancellationError()
        } catch let err as MetalioTransferError {
            if generation == connectGeneration {
                if err.kind == .unauthorized || err.kind == .tlsPinMismatch {
                    clearStaleOpenDeviceStateIfMatching(urlString: urlString)
                }
                errorText = err.message
            }
            throw err
        } catch {
            let err = MetalioTransferError(error.localizedDescription)
            if generation == connectGeneration {
                errorText = err.message
            }
            throw err
        }
    }

    private func probeOpenDeviceLocked(
        urlString: String,
        token: String,
        generation: UInt64
    ) async throws -> MetalioDeviceSnapshot {
        guard let endpoint = LANGrantTrigger.endpoint(forURL: urlString),
              let url = URL(string: urlString) else {
            throw MetalioTransferError(NativeText("无效的 open-device-v1 HTTPS 端点地址", "Invalid open-device-v1 HTTPS endpoint"))
        }
        let probe = try await openDeviceClient.fetchProbe(url: url, token: token)
        guard generation == connectGeneration else {
            throw MetalioTransferError(NativeText("连接请求已被更新的操作替代", "Connection superseded by a newer request"), kind: .cancelled)
        }
        activeMode = .openDevice(url: urlString, host: endpoint.host)
        openDeviceMeta = probe.meta
        snapshot = probe.snapshot
        lastHost = endpoint.host
        lastOpenDeviceURL = urlString
        lastMode = .openDevice
        if let devID = probe.meta?.deviceId.trimmingCharacters(in: .whitespacesAndNewlines), !devID.isEmpty {
            var map = deviceURLsByID
            map[devID.lowercased()] = urlString
            deviceURLsByID = map
        }
        // device-skills.md §5: cache under every binding key this device may be bound by.
        let skillKeys = [probe.meta?.deviceId, endpoint.host].compactMap { $0.flatMap(DeviceBotKey.metalio(deviceID:)) }
        for key in skillKeys {
            await DeviceSkillCache.shared.store(probe.skills, forDevice: key)
        }
        return probe.snapshot
    }

    /// Reconnects using whichever transport (open-device HTTPS or stock v2.0.89) was last active.
    func reconnectLast() async throws -> MetalioDeviceSnapshot {
        guard let target = resolvedTarget() else {
            throw MetalioTransferError("not_connected", kind: .notConnected)
        }
        switch target {
        case .openDevice(let url, _):
            return try await connectEnrolledOpenDevice(urlString: url)
        case .stock(let host):
            let outcome = await connectStock(host: host)
            switch outcome {
            case .success(let snap): return snap
            case .failure(let err): throw err
            }
        }
    }

    /// Forgets the enrolled open-device pins, Keychain Bearer token, and DeviceBotRegistry binding
    /// for the specified (or active/last) endpoint without affecting sibling devices or deleting Bots.
    func forgetOpenDevice(urlString: String? = nil) {
        let targetURL = urlString ?? activeOpenDeviceURL ?? lastOpenDeviceURL
        let targetEndpoint = LANGrantTrigger.endpoint(forURL: targetURL)
        let matchesActive: Bool
        if case .openDevice(let activeURL, _) = activeMode {
            matchesActive = (activeURL == targetURL)
                || (targetEndpoint != nil && LANGrantTrigger.endpoint(forURL: activeURL) == targetEndpoint)
        } else {
            matchesActive = false
        }
        let forgottenDeviceID = matchesActive ? openDeviceMeta?.deviceId : nil

        // Invalidate any in-flight connect or pairing so it cannot resurrect forgotten state.
        cancelLanPairing()
        connectGeneration &+= 1

        if !targetURL.isEmpty {
            openDeviceClient.forget(url: targetURL)
        }
        if let targetEndpoint {
            DeviceBotRegistry.shared.unbindMetalioDevice(host: targetEndpoint.host, deviceID: forgottenDeviceID)
        }
        if matchesActive {
            activeMode = nil
            snapshot = nil
            openDeviceMeta = nil
        }
        if targetURL == lastOpenDeviceURL
            || (targetEndpoint != nil && LANGrantTrigger.endpoint(forURL: lastOpenDeviceURL) == targetEndpoint) {
            lastOpenDeviceURL = ""
            if lastMode == .openDevice {
                lastMode = .stock
                if !MetalioAppBinding.isPrivateLANIPv4(lastHost) {
                    lastHost = ""
                }
            }
        }
        if !targetURL.isEmpty {
            var map = deviceURLsByID
            map = map.filter { _, storedURL in
                storedURL.caseInsensitiveCompare(targetURL) != .orderedSame
                    && (targetEndpoint == nil || LANGrantTrigger.endpoint(forURL: storedURL) != targetEndpoint)
            }
            deviceURLsByID = map
        }
        errorText = ""
        enrollmentRevision &+= 1
    }

    // MARK: - Unified Connect (Stock v2.0.89 or Enrolled / Enrollment JSON)

    func connect(
        deviceID: String?,
        fallbackHost: String? = nil
    ) async -> Result<MetalioDeviceSnapshot, MetalioTransferError> {
        let target = MetalioAppBinding.resolveReconnectTarget(
            requestedTarget: fallbackHost,
            deviceID: deviceID,
            knownDeviceURLs: deviceURLsByID,
            enrolledURLs: enrolledOpenDeviceURLsWithTokens(),
            lastOpenDeviceURL: lastOpenDeviceURL,
            lastHost: lastHost,
            lastMode: lastMode
        )
        switch target {
        case .openDeviceURL(let urlString):
            do {
                return .success(try await connectEnrolledOpenDevice(urlString: urlString))
            } catch is CancellationError {
                return .failure(MetalioTransferError(NativeText("连接已取消", "Connection cancelled"), kind: .cancelled))
            } catch let err as MetalioTransferError {
                return .failure(err)
            } catch {
                return .failure(MetalioTransferError(error.localizedDescription))
            }
        case .stockHost(let stockHost):
            return await connectStock(host: stockHost)
        case .needsPairing:
            let err = MetalioTransferError(
                NativeText("未找到该设备的已配对凭证，请在连接页重新配对", "No paired credentials found. Please pair again on the connection page."),
                kind: .unauthorized
            )
            errorText = err.message
            return .failure(err)
        }
    }

    func connect(host rawHost: String) async -> Result<MetalioDeviceSnapshot, MetalioTransferError> {
        let trimmed = rawHost.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmed.hasPrefix("{") {
            do {
                return .success(try await connectOpenDevice(enrollmentJson: trimmed))
            } catch is CancellationError {
                return .failure(MetalioTransferError("连接已取消", kind: .cancelled))
            } catch let err as MetalioTransferError {
                return .failure(err)
            } catch {
                return .failure(MetalioTransferError(error.localizedDescription))
            }
        }
        let target = MetalioAppBinding.resolveReconnectTarget(
            requestedTarget: trimmed.isEmpty ? nil : trimmed,
            deviceID: UUID(uuidString: trimmed) != nil ? trimmed : nil,
            knownDeviceURLs: deviceURLsByID,
            enrolledURLs: enrolledOpenDeviceURLsWithTokens(),
            lastOpenDeviceURL: lastOpenDeviceURL,
            lastHost: lastHost,
            lastMode: lastMode
        )
        switch target {
        case .openDeviceURL(let urlString):
            do {
                return .success(try await connectEnrolledOpenDevice(urlString: urlString))
            } catch is CancellationError {
                return .failure(MetalioTransferError("连接已取消", kind: .cancelled))
            } catch let err as MetalioTransferError {
                return .failure(err)
            } catch {
                return .failure(MetalioTransferError(error.localizedDescription))
            }
        case .stockHost(let stockHost):
            return await connectStock(host: stockHost)
        case .needsPairing:
            if !trimmed.isEmpty, MetalioAppBinding.normalizeTransferHost(trimmed) == nil {
                let err = MetalioTransferError(
                    NativeText("未找到该设备的已配对凭证，请在连接页重新配对", "No paired credentials found. Please pair again on the connection page."),
                    kind: .unauthorized
                )
                errorText = err.message
                return .failure(err)
            }
            return await connectStock(host: trimmed)
        }
    }

    private func connectStock(host trimmed: String) async -> Result<MetalioDeviceSnapshot, MetalioTransferError> {
        guard let normalized = MetalioAppBinding.normalizeTransferHost(trimmed.isEmpty ? MetalioAppBinding.defaultHotspotHost : trimmed) else {
            let err = MetalioTransferError(NativeText(
                "请输入合法的局域网 IP（如 192.168.1.50 或热点 192.168.4.1）",
                "Enter a valid LAN IP address (e.g. 192.168.1.50 or hotspot 192.168.4.1)"
            ))
            errorText = err.message
            return .failure(err)
        }
        let generation = beginConnectAttempt()
        defer { endConnectAttempt() }
        let client = MetalioTransferClient(host: normalized)
        defer { client.invalidate() }
        do {
            let snap = try await client.fetchSnapshot()
            guard generation == connectGeneration else {
                return .failure(MetalioTransferError("连接请求已被更新的操作替代", kind: .cancelled))
            }
            activeMode = .stock(host: normalized)
            openDeviceMeta = nil
            lastHost = normalized
            lastMode = .stock
            hostInput = normalized
            snapshot = snap
            return .success(snap)
        } catch is CancellationError {
            return .failure(MetalioTransferError("连接已取消", kind: .cancelled))
        } catch let err as MetalioTransferError {
            if generation == connectGeneration {
                errorText = err.message
            }
            return .failure(err)
        } catch {
            let err = MetalioTransferError(error.localizedDescription)
            if generation == connectGeneration {
                errorText = err.message
            }
            return .failure(err)
        }
    }

    func refresh() async -> Result<MetalioDeviceSnapshot, MetalioTransferError> {
        do {
            return .success(try await reconnectLast())
        } catch is CancellationError {
            return .failure(MetalioTransferError("刷新已取消", kind: .cancelled))
        } catch let err as MetalioTransferError {
            return .failure(err)
        } catch {
            return .failure(MetalioTransferError(error.localizedDescription))
        }
    }

    func disconnect(clearingSavedHost: Bool = false) {
        let activeOpenURL = activeOpenDeviceURL ?? ""
        let savedOpenURL = lastOpenDeviceURL
        let previousHost = activeHost ?? lastHost
        let previousDeviceID = openDeviceMeta?.deviceId
        cancelLanPairing()
        connectGeneration &+= 1
        activeMode = nil
        openDeviceMeta = nil
        snapshot = nil
        errorText = ""
        if clearingSavedHost {
            if !activeOpenURL.isEmpty {
                openDeviceClient.forget(url: activeOpenURL)
            }
            if !savedOpenURL.isEmpty && savedOpenURL != activeOpenURL {
                openDeviceClient.forget(url: savedOpenURL)
            }
            if !previousHost.isEmpty || previousDeviceID != nil {
                DeviceBotRegistry.shared.unbindMetalioDevice(host: previousHost, deviceID: previousDeviceID)
            }
            lastHost = ""
            lastOpenDeviceURL = ""
            lastMode = .stock
            deviceURLsByID = [:]
        }
    }

    private func resolvedTarget() -> ConnectionMode? {
        if let activeMode { return activeMode }
        let target = MetalioAppBinding.resolveReconnectTarget(
            requestedTarget: nil,
            deviceID: nil,
            knownDeviceURLs: deviceURLsByID,
            enrolledURLs: enrolledOpenDeviceURLsWithTokens(),
            lastOpenDeviceURL: lastOpenDeviceURL,
            lastHost: lastHost,
            lastMode: lastMode
        )
        switch target {
        case .openDeviceURL(let urlString):
            if let endpoint = LANGrantTrigger.endpoint(forURL: urlString) {
                return .openDevice(url: urlString, host: endpoint.host)
            }
            return nil
        case .stockHost(let host):
            return .stock(host: host)
        case .needsPairing:
            return nil
        }
    }

    // MARK: - Bot Tool Host Helpers

    func connectForBot(request: MetalioConnectRequest) async -> Result<MetalioDeviceSnapshot, MetalioTransferError> {
        if let host = request.host {
            let token = beginBotActivity("连接 Metalio · \(host)")
            defer { endBotActivity(token) }
            return await connect(host: host)
        }
        let token = beginBotActivity("连接 Metalio")
        defer { endBotActivity(token) }
        if resolvedTarget() != nil {
            do {
                return .success(try await reconnectLast())
            } catch is CancellationError {
                return .failure(MetalioTransferError("连接已取消", kind: .cancelled))
            } catch let err as MetalioTransferError {
                return .failure(err)
            } catch {
                return .failure(MetalioTransferError(error.localizedDescription))
            }
        }
        return await connect(host: MetalioAppBinding.defaultHotspotHost)
    }

    func connectForBot(host: String) async -> Result<MetalioDeviceSnapshot, MetalioTransferError> {
        await connectForBot(request: MetalioConnectRequest(host: host))
    }

    func listForBot() async -> Result<MetalioDeviceSnapshot, MetalioTransferError> {
        guard resolvedTarget() != nil else {
            return .failure(MetalioTransferError("not_connected", kind: .notConnected))
        }
        let token = beginBotActivity("读取 Metalio 应用列表")
        defer { endBotActivity(token) }
        do {
            return .success(try await reconnectLast())
        } catch is CancellationError {
            return .failure(MetalioTransferError("读取已取消", kind: .cancelled))
        } catch let err as MetalioTransferError {
            return .failure(err)
        } catch {
            return .failure(MetalioTransferError(error.localizedDescription))
        }
    }

    func installForBot(
        elfData: Data,
        elfSha256: String,
        iconXzic: Data,
        request: MetalioInstallRequest
    ) async -> Result<(host: String, elapsedMs: Int), MetalioTransferError> {
        guard !mutatingDevice else {
            return .failure(MetalioTransferError("当前正在向 Metalio 墨水屏传输或删除应用，请稍候", kind: .busy))
        }
        guard let target = resolvedTarget() else {
            return .failure(MetalioTransferError("not_connected", kind: .notConnected))
        }
        mutatingDevice = true
        defer { mutatingDevice = false }
        let generation = connectGeneration
        let activity = beginBotActivity("正在向 Metalio 安装「\(request.name)」…")
        defer { endBotActivity(activity) }
        let start = Date()
        do {
            switch target {
            case .openDevice(let urlString, let host):
                guard let url = URL(string: urlString),
                      let token = openDeviceClient.storedToken(forURL: urlString) else {
                    clearStaleOpenDeviceStateIfMatching(urlString: urlString)
                    return .failure(MetalioTransferError("not_connected", kind: .notConnected))
                }
                do {
                    try await openDeviceClient.installApp(
                        url: url,
                        token: token,
                        elfData: elfData,
                        elfSha256: elfSha256,
                        iconXzic: iconXzic,
                        request: request
                    )
                } catch let err as MetalioTransferError where err.kind == .unauthorized || err.kind == .tlsPinMismatch {
                    if generation == connectGeneration {
                        clearStaleOpenDeviceStateIfMatching(urlString: urlString)
                        errorText = err.message
                    }
                    throw err
                }
                if generation == connectGeneration {
                    if let probe = try? await openDeviceClient.fetchProbe(url: url, token: token),
                       generation == connectGeneration {
                        snapshot = probe.snapshot
                        openDeviceMeta = probe.meta ?? openDeviceMeta
                    }
                    if generation == connectGeneration {
                        activeMode = .openDevice(url: urlString, host: host)
                    }
                }
                let elapsedMs = Int((Date().timeIntervalSince(start) * 1000).rounded())
                return .success((host, elapsedMs))

            case .stock(let host):
                let client = MetalioTransferClient(host: host)
                defer { client.invalidate() }
                try await client.installApp(
                    elfData: elfData,
                    elfSha256: elfSha256,
                    iconXzic: iconXzic,
                    appId: request.appId,
                    name: request.name,
                    nameEn: request.nameEn,
                    version: request.version,
                    description: request.description
                )
                if generation == connectGeneration {
                    if let refreshed = try? await client.fetchSnapshot(), generation == connectGeneration {
                        snapshot = refreshed
                    }
                    if generation == connectGeneration {
                        activeMode = .stock(host: host)
                    }
                }
                let elapsedMs = Int((Date().timeIntervalSince(start) * 1000).rounded())
                return .success((host, elapsedMs))
            }
        } catch is CancellationError {
            return .failure(MetalioTransferError("安装已取消", kind: .cancelled))
        } catch let err as MetalioTransferError {
            return .failure(err)
        } catch {
            return .failure(MetalioTransferError(error.localizedDescription))
        }
    }

    func removeForBot(name: String) async -> Result<(host: String, deleted: Int), MetalioTransferError> {
        guard !mutatingDevice else {
            return .failure(MetalioTransferError("当前正在操作 Metalio 墨水屏，请稍候", kind: .busy))
        }
        guard let target = resolvedTarget() else {
            return .failure(MetalioTransferError("not_connected", kind: .notConnected))
        }
        mutatingDevice = true
        defer { mutatingDevice = false }
        let generation = connectGeneration
        let activity = beginBotActivity("正在删除 Metalio 应用「\(name)」…")
        defer { endBotActivity(activity) }
        do {
            switch target {
            case .openDevice(let urlString, let host):
                guard let url = URL(string: urlString),
                      let token = openDeviceClient.storedToken(forURL: urlString) else {
                    clearStaleOpenDeviceStateIfMatching(urlString: urlString)
                    return .failure(MetalioTransferError("not_connected", kind: .notConnected))
                }
                let deleted: Int
                do {
                    deleted = try await openDeviceClient.removeApp(url: url, token: token, name: name)
                } catch let err as MetalioTransferError where err.kind == .unauthorized || err.kind == .tlsPinMismatch {
                    if generation == connectGeneration {
                        clearStaleOpenDeviceStateIfMatching(urlString: urlString)
                        errorText = err.message
                    }
                    throw err
                }
                if generation == connectGeneration {
                    if let probe = try? await openDeviceClient.fetchProbe(url: url, token: token),
                       generation == connectGeneration {
                        snapshot = probe.snapshot
                        openDeviceMeta = probe.meta ?? openDeviceMeta
                    }
                    if generation == connectGeneration {
                        activeMode = .openDevice(url: urlString, host: host)
                    }
                }
                return .success((host, deleted))

            case .stock(let host):
                let client = MetalioTransferClient(host: host)
                defer { client.invalidate() }
                let deleted = try await client.deletePath("/metalio/e-ink/apps/\(name)", recursive: true)
                if generation == connectGeneration {
                    if let refreshed = try? await client.fetchSnapshot(), generation == connectGeneration {
                        snapshot = refreshed
                    }
                    if generation == connectGeneration {
                        activeMode = .stock(host: host)
                    }
                }
                return .success((host, deleted))
            }
        } catch is CancellationError {
            return .failure(MetalioTransferError("删除已取消", kind: .cancelled))
        } catch let err as MetalioTransferError {
            return .failure(err)
        } catch {
            return .failure(MetalioTransferError(error.localizedDescription))
        }
    }
}
