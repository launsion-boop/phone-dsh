// SPDX-License-Identifier: MIT
import Foundation
import Observation
import PhoneDSHADB
import UIKit

/// Serializes LAN TCP/IP ADB commands so single-client `adbd` never receives overlapping sockets.
actor TVAdbSerialGate {
    private var busy = false
    private var waiters: [CheckedContinuation<Void, Never>] = []

    func acquire() async {
        if !busy {
            busy = true
            return
        }
        await withCheckedContinuation { cont in
            waiters.append(cont)
        }
    }

    func tryAcquire() -> Bool {
        if busy { return false }
        busy = true
        return true
    }

    func release() {
        if let next = waiters.first {
            waiters.removeFirst()
            next.resume()
        } else {
            busy = false
        }
    }
}

enum TVRemoteTab: String, CaseIterable, Identifiable {
    case remote
    case apps
    case motion

    var id: String { rawValue }

    var label: String {
        switch self {
        case .remote: return NativeText("遥控", "Remote")
        case .apps: return NativeText("应用", "Apps")
        case .motion: return NativeText("体感", "Motion")
        }
    }
}

enum TVAdbConnectionState: Equatable {
    case disconnected
    case connecting
    case awaitingAuth
    case connected
}

enum TVAdbAction {
    case clearText
    case openSettings
    case openWifi
    case sleep
    case wakeup
    case launch
    case forceStop
}

struct TVInstalledApp: Identifiable, Equatable {
    let packageName: String
    let label: String
    var id: String { packageName }
}

struct TVPlayOnTVApp: Identifiable, Equatable {
    let id: String
    let name: String
    let type: String // "game" | "app"
}

enum TVAdbRemoteCommands {
    static let playOnTvAppsDir = "/sdcard/Android/data/com.voicestick.tv/files/apps"
    static let allowedKeyCodes: Set<Int> = [
        3, 4, 19, 20, 21, 22, 23, 24, 25, 26,
        66, 67, 82, 84, 85, 89, 90, 123, 164,
        166, 167, 176, 187, 223, 224, 279,
    ]
    static let protectedPackages: Set<String> = ["android", "com.android.systemui"]

    static func normalizeHost(_ raw: String) -> String {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if let colon = trimmed.lastIndex(of: ":"), !trimmed.contains("]") {
            return String(trimmed[..<colon])
        }
        return trimmed
    }

    static func parsePort(_ raw: String, fallback: UInt16 = 5555) -> UInt16 {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if let val = UInt16(trimmed), val > 0 { return val }
        return fallback
    }

    static func keyEventCommand(_ keyCode: Int) throws -> String {
        guard allowedKeyCodes.contains(keyCode) else {
            throw ADBFailure(NativeText("不支持的遥控器按键：\(keyCode)", "Unsupported remote key: \(keyCode)"))
        }
        return "input keyevent \(keyCode)"
    }

    static func tapCommand(xRatio: Double, yRatio: Double, width: Int, height: Int) -> String {
        let w = max(1, width)
        let h = max(1, height)
        let x = min(max(Int((min(max(xRatio, 0), 1) * Double(w)).rounded()), 0), w - 1)
        let y = min(max(Int((min(max(yRatio, 0), 1) * Double(h)).rounded()), 0), h - 1)
        return "input tap \(x) \(y)"
    }

    static func swipeCommand(
        x1Ratio: Double, y1Ratio: Double,
        x2Ratio: Double, y2Ratio: Double,
        durationMs: Int, width: Int, height: Int
    ) -> String {
        let w = max(1, width)
        let h = max(1, height)
        let x1 = min(max(Int((min(max(x1Ratio, 0), 1) * Double(w)).rounded()), 0), w - 1)
        let y1 = min(max(Int((min(max(y1Ratio, 0), 1) * Double(h)).rounded()), 0), h - 1)
        let x2 = min(max(Int((min(max(x2Ratio, 0), 1) * Double(w)).rounded()), 0), w - 1)
        let y2 = min(max(Int((min(max(y2Ratio, 0), 1) * Double(h)).rounded()), 0), h - 1)
        let dur = min(max(durationMs, 120), 1200)
        return "input swipe \(x1) \(y1) \(x2) \(y2) \(dur)"
    }

    static func encodeAsciiForInputText(_ text: String) -> String {
        var out = "'"
        for ch in text {
            if ch == " " {
                out.append("%s")
            } else if ch == "'" {
                out.append("'\\''")
            } else {
                out.append(ch)
            }
        }
        out.append("'")
        return out
    }

    static func inputTextCommand(_ text: String, submit: Bool) throws -> String {
        let clean = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty else {
            throw ADBFailure(NativeText("请输入要发送的文字", "Enter text to send"))
        }
        guard clean.count <= 500 else {
            throw ADBFailure(NativeText("单次发送文字不能超过 500 字", "Text cannot exceed 500 characters"))
        }
        guard clean.utf8.allSatisfy({ (0x20...0x7E).contains($0) }), !clean.contains("%s") else {
            throw ADBFailure(NativeText(
                "ADB 直输目前支持英文和数字，中文请在电视输入法中输入",
                "ADB text input supports ASCII letters and digits only; use the TV keyboard for CJK text"
            ))
        }
        let escaped = encodeAsciiForInputText(clean)
        return submit ? "input text \(escaped) && input keyevent 66" : "input text \(escaped)"
    }

    static func isValidPackage(_ pkg: String) -> Bool {
        guard pkg.count >= 3, pkg.count <= 200 else { return false }
        return pkg.range(of: #"^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$"#, options: .regularExpression) != nil
    }

    static func actionCommand(_ action: TVAdbAction, packageName: String = "") throws -> String {
        switch action {
        case .clearText:
            return "input keyevent 123 && input keyevent 67 67 67 67 67 67 67 67 67 67 67 67 67 67 67 67"
        case .openSettings:
            return "am start -a android.settings.SETTINGS"
        case .openWifi:
            return "am start -a android.settings.WIFI_SETTINGS"
        case .sleep:
            return "input keyevent 223"
        case .wakeup:
            return "input keyevent 224"
        case .launch:
            let pkg = packageName.trimmingCharacters(in: .whitespacesAndNewlines)
            guard isValidPackage(pkg) else {
                throw ADBFailure(NativeText("无效的应用包名", "Invalid app package name"))
            }
            return "monkey -p \(pkg) -c android.intent.category.LAUNCHER 1"
        case .forceStop:
            let pkg = packageName.trimmingCharacters(in: .whitespacesAndNewlines)
            guard isValidPackage(pkg) else {
                throw ADBFailure(NativeText("无效的应用包名", "Invalid app package name"))
            }
            guard !protectedPackages.contains(pkg) else {
                throw ADBFailure(NativeText("为防止失控，不允许强停系统核心进程", "Cannot force-stop protected system process"))
            }
            return "am force-stop \(pkg)"
        }
    }

    static func parseScreenSize(_ output: String) -> (Int, Int)? {
        let pattern = #"(\d+)x(\d+)"#
        guard let regex = try? NSRegularExpression(pattern: pattern) else { return nil }
        let ns = output as NSString
        let matches = regex.matches(in: output, range: NSRange(location: 0, length: ns.length))
        guard let last = matches.last, last.numberOfRanges == 3 else { return nil }
        let w = Int(ns.substring(with: last.range(at: 1))) ?? 0
        let h = Int(ns.substring(with: last.range(at: 2))) ?? 0
        guard w > 0, h > 0 else { return nil }
        return (w, h)
    }

    static func parseForegroundPackage(_ output: String) -> String {
        let line = output
            .components(separatedBy: .newlines)
            .first(where: { $0.contains("mCurrentFocus") || $0.contains("mFocusedApp") }) ?? output
        let pattern = #"([A-Za-z][A-Za-z0-9_]*\.[A-Za-z0-9_.]+)/"#
        guard let regex = try? NSRegularExpression(pattern: pattern) else { return "" }
        let ns = line as NSString
        guard let match = regex.firstMatch(in: line, range: NSRange(location: 0, length: ns.length)),
              match.numberOfRanges >= 2 else { return "" }
        return ns.substring(with: match.range(at: 1))
    }

    static func parsePackageList(_ output: String) -> [TVInstalledApp] {
        var seen = Set<String>()
        var pkgs: [String] = []
        for rawLine in output.components(separatedBy: .newlines) {
            let trimmed = rawLine.trimmingCharacters(in: .whitespacesAndNewlines)
            let pkg = trimmed.hasPrefix("package:") ? String(trimmed.dropFirst(8)).trimmingCharacters(in: .whitespacesAndNewlines) : trimmed
            if isValidPackage(pkg), seen.insert(pkg).inserted {
                pkgs.append(pkg)
            }
        }
        return pkgs.sorted().map { TVInstalledApp(packageName: $0, label: friendlyAppLabel($0)) }
    }

    static func friendlyAppLabel(_ pkg: String) -> String {
        let parts = pkg.split(separator: ".").map(String.init).filter { !$0.isEmpty }
        guard let tail = parts.last else { return pkg }
        let lower = tail.lowercased()
        let chosen = (lower == "tv" || lower == "android") && parts.count >= 2 ? parts[parts.count - 2] : tail
        return chosen.prefix(1).uppercased() + chosen.dropFirst()
    }

    static func isValidPlayOnTvId(_ raw: String) -> Bool {
        let id = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard id != ".", id != "..", id.count >= 1, id.count <= 64 else { return false }
        return id.range(of: #"^[A-Za-z0-9._-]{1,64}$"#, options: .regularExpression) != nil
    }

    static func playOnTvHomeCommand() -> String {
        "am start -a android.intent.action.VIEW -d 'playontv://home'"
    }

    static func screenshotCommand() -> String {
        "p=/data/local/tmp/.pdsh_cap_$$.png; trap 'rm -f \"$p\"' EXIT; if (screencap -p \"$p\" 2>/dev/null || screencap -p -d 0 \"$p\" 2>/dev/null) && [ -s \"$p\" ]; then cat \"$p\"; else screencap -p || screencap -p -d 0; fi"
    }

    static func playOnTvOpenAppCommand(_ rawAppId: String) throws -> String {
        let id = rawAppId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard isValidPlayOnTvId(id) else {
            throw ADBFailure(NativeText("无效的 PlayOnTV 应用 ID", "Invalid PlayOnTV app ID"))
        }
        return "am start -a android.intent.action.VIEW -d 'playontv://open/\(id)'"
    }

    static func playOnTvOpenUrlCommand(_ rawUrl: String) throws -> String {
        let clean = rawUrl.trimmingCharacters(in: .whitespacesAndNewlines)
        guard clean.hasPrefix("http://") || clean.hasPrefix("https://") else {
            throw ADBFailure(NativeText("请输入以 http:// 或 https:// 开头的网页地址", "Enter a URL starting with http:// or https://"))
        }
        guard clean.count <= 1500,
              !clean.unicodeScalars.contains(where: { CharacterSet.controlCharacters.contains($0) || CharacterSet.whitespacesAndNewlines.contains($0) }) else {
            throw ADBFailure(NativeText("网页地址格式无效", "Invalid URL format"))
        }
        var allowed = CharacterSet.alphanumerics
        allowed.insert(charactersIn: "-._~")
        guard let encoded = clean.addingPercentEncoding(withAllowedCharacters: allowed) else {
            throw ADBFailure(NativeText("网页地址编码失败", "Failed to encode URL"))
        }
        return "am start -a android.intent.action.VIEW -d 'playontv://url?src=\(encoded)'"
    }

    static func playOnTvDeleteAppCommand(_ rawAppId: String) throws -> String {
        let id = rawAppId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard isValidPlayOnTvId(id) else {
            throw ADBFailure(NativeText("无效的 PlayOnTV 应用 ID", "Invalid PlayOnTV app ID"))
        }
        return "rm -rf -- '\(playOnTvAppsDir)/\(id)' && \(playOnTvHomeCommand())"
    }

    static func playOnTvDsuSubscribeCommand(_ rawHost: String, port: Int = 26760) throws -> String {
        let host = normalizeHost(rawHost)
        guard !host.isEmpty, host.count <= 253,
              !host.contains(where: { $0.isWhitespace || "'\"/\\@?#".contains($0) }) else {
            throw ADBFailure(NativeText("无效的 DSU 服务器地址", "Invalid DSU server address"))
        }
        let safePort = min(max(port, 1), 65535)
        return "am start -a android.intent.action.VIEW -d 'playontv://dsu?host=\(host)&port=\(safePort)'"
    }

    static func playOnTvListAppsCommand() -> String {
        "d='\(playOnTvAppsDir)'; if [ -d \"$d\" ]; then for p in \"$d\"/*; do [ -d \"$p\" ] || continue; id=${p##*/}; if [ -f \"$p/playontv.json\" ]; then printf '__PDSH_APP__:%s\\n' \"$id\"; cat \"$p/playontv.json\"; printf '\\n__PDSH_APP_END__\\n'; elif [ -f \"$p/index.html\" ]; then printf '__PDSH_APP__:%s\\n{\"type\":\"app\"}\\n__PDSH_APP_END__\\n' \"$id\"; fi; done; fi"
    }

    static func parsePlayOnTvApps(_ output: String) -> [TVPlayOnTVApp] {
        var result: [TVPlayOnTVApp] = []
        var seen = Set<String>()
        let blocks = output.components(separatedBy: "__PDSH_APP__:")
        for block in blocks.dropFirst() {
            let trimmedBlock = block.components(separatedBy: "__PDSH_APP_END__").first ?? block
            let parts = trimmedBlock.split(separator: "\n", maxSplits: 1, omittingEmptySubsequences: false)
            let id = String(parts.first ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            guard isValidPlayOnTvId(id), seen.insert(id).inserted else { continue }
            let jsonBody = parts.count > 1 ? String(parts[1]).trimmingCharacters(in: .whitespacesAndNewlines) : ""
            var name = id
            var type = "app"
            if jsonBody.hasPrefix("{"),
               let data = jsonBody.data(using: .utf8),
               let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any] {
                let rawName = (obj["name"] as? String) ?? (obj["title"] as? String) ?? id
                let cleanedName = rawName.trimmingCharacters(in: .whitespacesAndNewlines)
                if !cleanedName.isEmpty { name = cleanedName }
                let rawType = (obj["type"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() ?? "game"
                type = rawType == "app" ? "app" : "game"
            }
            result.append(TVPlayOnTVApp(id: id, name: name, type: type))
        }
        return result
    }
}

/// Serialized LAN TCP/IP ADB remote model inspired by StudyOnTV's `TvRemoteSheet`.
@MainActor
@Observable
final class TVAdbRemoteModel {
    var host: String
    var portText: String

    private(set) var connectionState: TVAdbConnectionState = .disconnected
    private(set) var deviceModel: String = ""
    private(set) var screenWidth: Int = 0
    private(set) var screenHeight: Int = 0
    private(set) var foregroundApp: String = ""
    private(set) var statusMessage: String = ""
    private(set) var toastMessage: String = ""
    private(set) var sendingText = false
    private(set) var screenshotImage: UIImage?
    private(set) var screenshotLoading = false
    private(set) var autoRefresh = false
    private(set) var installedApps: [TVInstalledApp] = []
    private(set) var playOnTvApps: [TVPlayOnTVApp] = []
    private(set) var appsLoading = false
    private(set) var appsLoaded = false

    @ObservationIgnored private let client = ADBClient()
    @ObservationIgnored private let inputChannel = TVADBInputChannel()
    @ObservationIgnored private let gate = TVAdbSerialGate()
    @ObservationIgnored private var autoRefreshTask: Task<Void, Never>?
    @ObservationIgnored private var toastTask: Task<Void, Never>?
    @ObservationIgnored private let hapticLight = UIImpactFeedbackGenerator(style: .light)

    var connected: Bool { connectionState == .connected }

    var stateLabel: String {
        switch connectionState {
        case .connected: return deviceModel.isEmpty ? NativeText("已连接", "Connected") : deviceModel
        case .connecting: return NativeText("连接中…", "Connecting…")
        case .awaitingAuth: return NativeText("请在电视点允许", "Allow on TV")
        case .disconnected: return NativeText("未连接 ADB", "ADB Disconnected")
        }
    }

    init(initialHost: String? = nil, initialPort: Int? = nil) {
        let saved = ADBSettings.shared.load()
        let explicitHost = initialHost?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        if !explicitHost.isEmpty {
            self.host = TVAdbRemoteCommands.normalizeHost(explicitHost)
        } else if !saved.host.isEmpty {
            self.host = TVAdbRemoteCommands.normalizeHost(saved.host)
        } else if let last = TVDeviceDirectory.shared.lastEndpoint() {
            self.host = TVAdbRemoteCommands.normalizeHost(last.host)
        } else {
            self.host = ""
        }
        let resolvedPort = initialPort.flatMap { (1...65535).contains($0) ? $0 : nil } ?? Int(saved.port)
        self.portText = String(resolvedPort > 0 ? resolvedPort : 5555)
    }

    private func resolveEndpoint() -> ADBEndpoint? {
        let h = TVAdbRemoteCommands.normalizeHost(host)
        guard !h.isEmpty else { return nil }
        let p = TVAdbRemoteCommands.parsePort(portText)
        return try? ADBEndpoint(host: h, port: p)
    }

    func triggerHaptic() {
        hapticLight.impactOccurred()
    }

    private func withGate(tryOnly: Bool = false, _ work: () async throws -> Void) async rethrows {
        if tryOnly {
            guard await gate.tryAcquire() else { return }
        } else {
            await gate.acquire()
        }
        do {
            try await work()
            await gate.release()
        } catch {
            await gate.release()
            throw error
        }
    }

    func closeFastInput() {
        let ch = inputChannel
        Task { await ch.close() }
    }

    func connect(silent: Bool = false) {
        guard let endpoint = resolveEndpoint() else {
            connectionState = .disconnected
            statusMessage = NativeText("请先填写电视局域网 IP 地址", "Enter TV LAN IP address first")
            return
        }
        host = endpoint.host
        portText = String(endpoint.port)
        connectionState = .connecting
        if !silent { statusMessage = "" }
        let startedAt = Date()
        DebugTelemetry.action("tv_remote", "connect", fields: ["port": endpoint.port, "silent": silent])
        Task { [weak self] in
            guard let self else { return }
            do {
                await self.inputChannel.reset(endpoint: endpoint)
                try await self.withGate {
                    let res = try await self.client.shell(
                        endpoint: endpoint,
                        command: "getprop ro.product.model; echo __PDSH_SIZE__; wm size; echo __PDSH_FG__; dumpsys window | grep -E 'mCurrentFocus|mFocusedApp'",
                        timeout: 8,
                        outputLimit: 64 * 1024
                    )
                    let text = String(decoding: res.stdout, as: UTF8.self)
                    let parts = text.components(separatedBy: "__PDSH_SIZE__")
                    let model = parts.first?
                        .components(separatedBy: .newlines)
                        .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
                        .first(where: { !$0.isEmpty }) ?? ""
                    let rest = (parts.count > 1 ? parts[1] : "").components(separatedBy: "__PDSH_FG__")
                    let size = TVAdbRemoteCommands.parseScreenSize(rest.first ?? "")
                    let fg = TVAdbRemoteCommands.parseForegroundPackage(rest.count > 1 ? rest[1] : "")
                    self.connectionState = .connected
                    self.deviceModel = model
                    if let size {
                        self.screenWidth = size.0
                        self.screenHeight = size.1
                    }
                    self.foregroundApp = fg
                    self.statusMessage = ""
                    if !silent { self.showToast(NativeText("ADB 遥控已连接", "ADB remote connected")) }
                    DebugTelemetry.result("tv_remote", "connect", ok: true,
                                          durationMs: DebugTelemetry.ms(since: startedAt),
                                          fields: ["port": endpoint.port,
                                                   "foreground_app": DebugTelemetry.text(fg, maxChars: 80)])
                }
                await self.inputChannel.warmUp(endpoint: endpoint)
            } catch {
                self.handleError(error, prefix: NativeText("连接 ADB 失败", "ADB connect failed"))
                DebugTelemetry.result("tv_remote", "connect", ok: false,
                                      durationMs: DebugTelemetry.ms(since: startedAt),
                                      error: error.localizedDescription,
                                      fields: ["port": endpoint.port])
            }
        }
    }

    func sendKey(_ keyCode: Int) {
        triggerHaptic()
        DebugTelemetry.action("tv_remote", "key_press", fields: [
            "key_code": keyCode,
            "connected": connected,
        ])
        guard let cmd = try? TVAdbRemoteCommands.keyEventCommand(keyCode) else {
            showToast(NativeText("不支持的按键：\(keyCode)", "Unsupported key: \(keyCode)"))
            return
        }
        guard let endpoint = resolveEndpoint() else {
            showToast(NativeText("请先填写电视 IP", "Enter TV IP first"))
            return
        }
        Task { [weak self] in
            guard let self else { return }
            do {
                let fastOk = await self.inputChannel.sendKey(endpoint: endpoint, keyCode: keyCode)
                if !fastOk {
                    try await self.withGate {
                        _ = try await self.client.shell(endpoint: endpoint, command: cmd, timeout: 5, outputLimit: 8 * 1024)
                    }
                }
                if !self.connected {
                    self.connectionState = .connected
                    self.statusMessage = ""
                }
            } catch {
                self.handleError(error, prefix: NativeText("发送按键失败", "Key failed"))
            }
        }
    }

    func sendText(_ text: String, submit: Bool, onSent: @escaping () -> Void) {
        let cmd: String
        do {
            cmd = try TVAdbRemoteCommands.inputTextCommand(text, submit: submit)
        } catch {
            showToast(error.localizedDescription)
            return
        }
        guard let endpoint = resolveEndpoint() else {
            showToast(NativeText("请先填写电视 IP", "Enter TV IP first"))
            return
        }
        sendingText = true
        Task { [weak self] in
            guard let self else { return }
            defer { self.sendingText = false }
            do {
                try await self.withGate {
                    _ = try await self.client.shell(endpoint: endpoint, command: cmd, timeout: 6, outputLimit: 8 * 1024)
                    onSent()
                    self.showToast(submit ? NativeText("已发送并确认", "Sent & submitted") : NativeText("已发送到电视", "Sent to TV"))
                }
            } catch {
                self.handleError(error, prefix: NativeText("发送文字失败", "Send text failed"))
            }
        }
    }

    func runAction(_ action: TVAdbAction, packageName: String = "", successToast: String? = nil) {
        triggerHaptic()
        let cmd: String
        do {
            cmd = try TVAdbRemoteCommands.actionCommand(action, packageName: packageName)
        } catch {
            showToast(error.localizedDescription)
            return
        }
        guard let endpoint = resolveEndpoint() else {
            showToast(NativeText("请先填写电视 IP", "Enter TV IP first"))
            return
        }
        Task { [weak self] in
            guard let self else { return }
            do {
                try await self.withGate {
                    _ = try await self.client.shell(endpoint: endpoint, command: cmd, timeout: 8, outputLimit: 16 * 1024)
                }
                if let successToast, !successToast.isEmpty { self.showToast(successToast) }
                if action == .launch || action == .forceStop {
                    try? await Task.sleep(for: .milliseconds(450))
                    self.refreshForegroundApp()
                }
            } catch {
                self.handleError(error, prefix: NativeText("执行失败", "Action failed"))
            }
        }
    }

    func captureScreenshot(silent: Bool = false) {
        guard let endpoint = resolveEndpoint() else { return }
        if !silent { screenshotLoading = true }
        Task { [weak self] in
            guard let self else { return }
            defer { if !silent { self.screenshotLoading = false } }
            do {
                try await self.withGate(tryOnly: silent) {
                    let res = try await self.client.shell(
                        endpoint: endpoint,
                        command: TVAdbRemoteCommands.screenshotCommand(),
                        timeout: 15,
                        outputLimit: 16 * 1024 * 1024
                    )
                    if res.stdout.count >= 64, let img = UIImage(data: res.stdout) {
                        self.screenshotImage = img
                        let pw = Int(img.size.width * img.scale)
                        let ph = Int(img.size.height * img.scale)
                        if pw > 0, ph > 0 {
                            self.screenWidth = pw
                            self.screenHeight = ph
                        }
                        self.connectionState = .connected
                        self.statusMessage = ""
                    } else if !silent {
                        let errDetail = String(decoding: res.stderr, as: UTF8.self)
                            .trimmingCharacters(in: .whitespacesAndNewlines)
                        let msg = errDetail.isEmpty
                            ? NativeText("截屏数据为空（可能当前电视界面受保护或不支持截屏）", "Empty screenshot (protected screen or unsupported)")
                            : NativeText("截屏失败：\(errDetail.prefix(100))", "Screenshot failed: \(errDetail.prefix(100))")
                        self.showToast(msg)
                    }
                }
            } catch {
                if !silent {
                    self.handleError(error, prefix: NativeText("获取画面失败", "Screenshot failed"))
                }
            }
        }
    }

    func tapScreen(xRatio: Double, yRatio: Double) {
        triggerHaptic()
        guard let endpoint = resolveEndpoint() else { return }
        let w = screenWidth > 0 ? screenWidth : 1920
        let h = screenHeight > 0 ? screenHeight : 1080
        let px = min(max(Int((min(max(xRatio, 0), 1) * Double(w)).rounded()), 0), w - 1)
        let py = min(max(Int((min(max(yRatio, 0), 1) * Double(h)).rounded()), 0), h - 1)
        let cmd = TVAdbRemoteCommands.tapCommand(xRatio: xRatio, yRatio: yRatio, width: w, height: h)
        Task { [weak self] in
            guard let self else { return }
            do {
                let fastOk = await self.inputChannel.sendTap(endpoint: endpoint, x: px, y: py)
                if !fastOk {
                    try await self.withGate {
                        _ = try await self.client.shell(endpoint: endpoint, command: cmd, timeout: 5, outputLimit: 8 * 1024)
                    }
                }
                try? await Task.sleep(for: .milliseconds(550))
                self.captureScreenshot(silent: true)
            } catch {
                self.handleError(error, prefix: NativeText("点击画面失败", "Tap failed"))
            }
        }
    }

    func swipeScreen(x1Ratio: Double, y1Ratio: Double, x2Ratio: Double, y2Ratio: Double, durationMs: Int) {
        triggerHaptic()
        guard let endpoint = resolveEndpoint() else { return }
        let w = screenWidth > 0 ? screenWidth : 1920
        let h = screenHeight > 0 ? screenHeight : 1080
        let sx = min(max(Int((min(max(x1Ratio, 0), 1) * Double(w)).rounded()), 0), w - 1)
        let sy = min(max(Int((min(max(y1Ratio, 0), 1) * Double(h)).rounded()), 0), h - 1)
        let ex = min(max(Int((min(max(x2Ratio, 0), 1) * Double(w)).rounded()), 0), w - 1)
        let ey = min(max(Int((min(max(y2Ratio, 0), 1) * Double(h)).rounded()), 0), h - 1)
        let dur = min(max(durationMs, 120), 1200)
        let cmd = TVAdbRemoteCommands.swipeCommand(
            x1Ratio: x1Ratio, y1Ratio: y1Ratio,
            x2Ratio: x2Ratio, y2Ratio: y2Ratio,
            durationMs: dur, width: w, height: h
        )
        Task { [weak self] in
            guard let self else { return }
            do {
                let fastOk = await self.inputChannel.sendSwipe(
                    endpoint: endpoint, x1: sx, y1: sy, x2: ex, y2: ey, durationMs: dur
                )
                if !fastOk {
                    try await self.withGate {
                        _ = try await self.client.shell(endpoint: endpoint, command: cmd, timeout: 6, outputLimit: 8 * 1024)
                    }
                }
                try? await Task.sleep(for: .milliseconds(550))
                self.captureScreenshot(silent: true)
            } catch {
                self.handleError(error, prefix: NativeText("滑动画面失败", "Swipe failed"))
            }
        }
    }

    func setAutoRefresh(_ enabled: Bool) {
        autoRefresh = enabled
        autoRefreshTask?.cancel()
        autoRefreshTask = nil
        if enabled {
            autoRefreshTask = Task { [weak self] in
                while let self, !Task.isCancelled {
                    try? await Task.sleep(for: .seconds(2))
                    if self.connected {
                        self.captureScreenshot(silent: true)
                    }
                }
            }
        }
    }

    func stopAutoRefresh() {
        autoRefreshTask?.cancel()
        autoRefreshTask = nil
        autoRefresh = false
    }

    func openPlayOnTvHome() {
        runPlayOnTvShell(
            command: TVAdbRemoteCommands.playOnTvHomeCommand(),
            successToast: NativeText("已打开 PlayOnTV 大厅", "Opened PlayOnTV lobby")
        )
    }

    func openPlayOnTvApp(_ app: TVPlayOnTVApp) {
        do {
            let cmd = try TVAdbRemoteCommands.playOnTvOpenAppCommand(app.id)
            runPlayOnTvShell(
                command: cmd,
                successToast: NativeText("已在电视启动 \(app.name)", "Launched \(app.name)")
            )
        } catch {
            showToast(error.localizedDescription)
        }
    }

    func openPlayOnTvUrl(_ rawUrl: String, onSent: @escaping () -> Void) {
        do {
            let cmd = try TVAdbRemoteCommands.playOnTvOpenUrlCommand(rawUrl)
            runPlayOnTvShell(
                command: cmd,
                successToast: NativeText("已在 PlayOnTV 打开网页", "Opened URL in PlayOnTV"),
                onSuccess: onSent
            )
        } catch {
            showToast(error.localizedDescription)
        }
    }

    func deletePlayOnTvApp(_ app: TVPlayOnTVApp) {
        do {
            let cmd = try TVAdbRemoteCommands.playOnTvDeleteAppCommand(app.id)
            runPlayOnTvShell(
                command: cmd,
                successToast: NativeText("已删除 \(app.name)", "Deleted \(app.name)")
            ) { [weak self] in
                self?.playOnTvApps.removeAll { $0.id == app.id }
            }
        } catch {
            showToast(error.localizedDescription)
        }
    }

    private func runPlayOnTvShell(command: String, successToast: String, onSuccess: (() -> Void)? = nil) {
        triggerHaptic()
        guard let endpoint = resolveEndpoint() else {
            showToast(NativeText("请先填写电视 IP", "Enter TV IP first"))
            return
        }
        Task { [weak self] in
            guard let self else { return }
            do {
                try await self.withGate {
                    _ = try await self.client.shell(endpoint: endpoint, command: command, timeout: 8, outputLimit: 16 * 1024)
                    onSuccess?()
                    self.showToast(successToast)
                }
            } catch {
                self.handleError(error, prefix: NativeText("PlayOnTV 指令失败", "PlayOnTV command failed"))
            }
        }
    }

    func loadInstalledApps(force: Bool = false) {
        if !force && (appsLoaded || appsLoading) { return }
        guard let endpoint = resolveEndpoint() else { return }
        appsLoading = true
        Task { [weak self] in
            guard let self else { return }
            defer { self.appsLoading = false }
            do {
                try await self.withGate {
                    let pkgRes = try await self.client.shell(
                        endpoint: endpoint,
                        command: "pm list packages -3",
                        timeout: 10,
                        outputLimit: 256 * 1024
                    )
                    let playRes = try? await self.client.shell(
                        endpoint: endpoint,
                        command: TVAdbRemoteCommands.playOnTvListAppsCommand(),
                        timeout: 6,
                        outputLimit: 64 * 1024
                    )
                    let fgRes = try? await self.client.shell(
                        endpoint: endpoint,
                        command: "dumpsys window | grep -E 'mCurrentFocus|mFocusedApp'",
                        timeout: 5,
                        outputLimit: 32 * 1024
                    )
                    let apps = TVAdbRemoteCommands.parsePackageList(String(decoding: pkgRes.stdout, as: UTF8.self))
                    let playApps = playRes.map { TVAdbRemoteCommands.parsePlayOnTvApps(String(decoding: $0.stdout, as: UTF8.self)) } ?? []
                    let fg = fgRes.map { TVAdbRemoteCommands.parseForegroundPackage(String(decoding: $0.stdout, as: UTF8.self)) } ?? ""
                    self.installedApps = apps
                    self.playOnTvApps = playApps
                    self.appsLoaded = true
                    if !fg.isEmpty { self.foregroundApp = fg }
                }
            } catch {
                self.handleError(error, prefix: NativeText("读取应用列表失败", "Failed to list apps"))
            }
        }
    }

    func refreshForegroundApp() {
        guard let endpoint = resolveEndpoint() else { return }
        Task { [weak self] in
            guard let self else { return }
            await self.withGate(tryOnly: true) {
                if let res = try? await self.client.shell(
                    endpoint: endpoint,
                    command: "dumpsys window | grep -E 'mCurrentFocus|mFocusedApp'",
                    timeout: 5,
                    outputLimit: 32 * 1024
                ) {
                    let fg = TVAdbRemoteCommands.parseForegroundPackage(String(decoding: res.stdout, as: UTF8.self))
                    if !fg.isEmpty { self.foregroundApp = fg }
                }
            }
        }
    }

    func stopAll() {
        stopAutoRefresh()
        closeFastInput()
        toastTask?.cancel()
        toastTask = nil
    }

    private func handleError(_ error: Error, prefix: String) {
        let kind = (error as? ADBFailure)?.kind
        let raw = error.localizedDescription
        let awaiting = kind == .unauthorized ||
            raw.localizedCaseInsensitiveContains("authoriz") ||
            raw.contains("允许")
        let msg = awaiting
            ? NativeText("请在电视屏幕上点「一律允许」后重试", "Tap Allow on the TV screen and retry")
            : (raw.isEmpty ? prefix : "\(prefix)：\(raw)")
        connectionState = awaiting ? .awaitingAuth : .disconnected
        statusMessage = msg
        showToast(msg)
    }

    private func showToast(_ message: String) {
        toastMessage = message
        toastTask?.cancel()
        toastTask = Task { [weak self] in
            try? await Task.sleep(for: .milliseconds(2200))
            if self?.toastMessage == message {
                self?.toastMessage = ""
            }
        }
    }
}
