// SPDX-License-Identifier: MIT

import Foundation

/// Behaviour of the five P26 Metalio ELF app tools (`spec/device/v1/metalio-elf-app.md` §4).
/// Works with stock unmodified Metalio E-Ink 4 Plus v2.0.89+ firmware over its built-in
/// Wi-Fi / AP file transfer service (`ap_transfer.cc`).
public actor MetalioAppToolHost {
    public typealias DeviceKeyResolver = @Sendable (_ botID: String) async -> String?
    public typealias DeviceConnector = @Sendable (MetalioConnectRequest) async -> MetalioConnectOutcome
    public typealias AppBuilder = @Sendable (MetalioBuildRequest) async -> MetalioBuildOutcome
    public typealias AppLister = @Sendable () async -> MetalioListOutcome
    public typealias BuildLookup = @Sendable (_ elfSha256: String) async -> MetalioCachedBuild?
    public typealias ConnectedHostReader = @Sendable () async -> String?
    public typealias AppInstaller = @Sendable (MetalioInstallRequest) async -> MetalioInstallOutcome
    public typealias AppRemover = @Sendable (MetalioRemoveRequest) async -> MetalioRemoveOutcome
    public typealias ApprovalRequest = @Sendable (BotToolEffect) async -> BotApprovalOutcome

    public static let reconnectPrompt =
        "请先在手机「发现 › 设备」中完成 Metalio 墨水屏局域网配对或连接；若运行原版 v2.0.89+ 固件，请在墨水屏打开「传输」页选择「WIFI 传输」或「热点传输」（192.168.4.1）并把屏幕显示的局域网 IP 发给我。"

    private static let errorCodes: Set<String> = [
        "not_bound", "not_connected", "invalid_host", "invalid_arguments", "no_build",
        "app_not_found", "busy", "build_failed", "connect_failed", "install_failed",
        "remove_failed", "approval_denied", "permission_denied",
    ]

    private let deviceKey: DeviceKeyResolver
    private let connector: DeviceConnector
    private let builder: AppBuilder
    private let lister: AppLister
    private let buildLookup: BuildLookup
    private let connectedHost: ConnectedHostReader
    private let installer: AppInstaller
    private let remover: AppRemover
    private var buildingApp = false
    private var mutatingDevice = false

    public init(deviceKey: @escaping DeviceKeyResolver,
                connect: @escaping DeviceConnector,
                build: @escaping AppBuilder,
                listApps: @escaping AppLister,
                lookupBuild: @escaping BuildLookup,
                connectedHost: @escaping ConnectedHostReader,
                install: @escaping AppInstaller,
                remove: @escaping AppRemover) {
        self.deviceKey = deviceKey
        self.connector = connect
        self.builder = build
        self.lister = listApps
        self.buildLookup = lookupBuild
        self.connectedHost = connectedHost
        self.installer = install
        self.remover = remove
    }

    public func isBound(botID: String) async -> Bool {
        guard let key = await deviceKey(botID) else { return false }
        return MetalioAppBinding.matches(key)
    }

    private static let notBound = BotMCPCallResult.failure(
        "not_bound", "这个 Bot 没有绑定 Metalio 墨水屏，不能使用 Metalio 应用工具")

    static func failure(_ code: String, _ message: String) -> BotMCPCallResult {
        .failure(errorCodes.contains(code) ? code : "connect_failed", message)
    }

    private static func failureWithReconnect(_ code: String, _ detail: String) -> BotMCPCallResult {
        let message = detail.isEmpty ? reconnectPrompt : "\(detail)。\(reconnectPrompt)"
        return failure(code, message)
    }

    // MARK: - MetalioConnect

    public func connect(arguments: BotJSONValue, principal: BotGatewayPrincipal) async -> BotMCPCallResult {
        guard await isBound(botID: principal.botId) else { return Self.notBound }
        guard Self.hasOnlyKeys(arguments, allowed: ["host"]),
              case .object(let args) = arguments else {
            return Self.failure("invalid_arguments", "MetalioConnect 只接受可选的 host（局域网内网 IPv4）；配对凭据仅在手机原生界面处理，不能通过工具参数传入")
        }

        let targetHost: String?
        if let rawVal = args["host"] {
            guard let raw = rawVal.stringValue,
                  let normalized = MetalioAppBinding.normalizeTransferHost(raw) else {
                return Self.failureWithReconnect(
                    "invalid_host",
                    "设备地址不是合法的局域网内网 IPv4（例如 192.168.1.50 或热点 192.168.4.1；禁止公网地址与 127.0.0.1）")
            }
            targetHost = normalized
        } else {
            // Omitted host keeps the enrolled-session reconnect branch reachable; the transport
            // falls back to the stock hotspot only when nothing is enrolled.
            targetHost = nil
        }
        switch await connector(MetalioConnectRequest(host: targetHost)) {
        case .connected(let snap):
            return .success(Self.snapshotJSON(snap))
        case .failed(let code, let message):
            return Self.failureWithReconnect(code, message)
        }
    }

    // MARK: - MetalioAppBuild

    public func build(arguments: BotJSONValue, principal: BotGatewayPrincipal) async -> BotMCPCallResult {
        guard await isBound(botID: principal.botId) else { return Self.notBound }
        guard Self.hasOnlyKeys(arguments, allowed: ["source", "iconPbm"]),
              case .object(let args) = arguments else {
            return Self.failure("invalid_arguments", "MetalioAppBuild 只接受可选的 source 与 iconPbm")
        }
        var source: String?
        if let rawSource = args["source"] {
            guard let str = rawSource.stringValue, !str.isEmpty else {
                return Self.failure("invalid_arguments", "source 必须是非空字符串（省略则编译内置示例应用）")
            }
            guard str.utf8.count <= MetalioAppBinding.maxSourceBytes else {
                return Self.failure("invalid_arguments", "source 超过最大长度 \(MetalioAppBinding.maxSourceBytes) 字节")
            }
            source = str
        }
        var iconPbm: String?
        if let rawIcon = args["iconPbm"] {
            guard let str = rawIcon.stringValue, !str.isEmpty,
                  str.utf8.count <= MetalioAppBinding.maxIconPbmBytes else {
                return Self.failure("invalid_arguments", "iconPbm 必须是非空且不超过 32 KiB 的 128x128 PBM 文本")
            }
            iconPbm = str
        }
        guard !buildingApp else {
            return Self.failure("busy", "当前已有一次编译正在进行，请稍候再试")
        }
        buildingApp = true
        defer { buildingApp = false }
        switch await builder(MetalioBuildRequest(source: source, iconPbm: iconPbm)) {
        case .built(let info):
            return .success(.object([
                "ok": .bool(true),
                "target": .string("esp32s31"),
                "abiVersion": .number(1),
                "elfSha256": .string(info.elfSha256),
                "bytes": .number(Double(info.bytes)),
                "compileMs": .number(Double(info.compileMs)),
                "linkMs": .number(Double(info.linkMs)),
                "totalMs": .number(Double(info.totalMs)),
            ]))
        case .busy:
            return Self.failure("busy", "当前已有一次编译正在进行，请稍候再试")
        case .failed(let code, let message):
            return Self.failure(code == "build_failed" ? code : "build_failed", message)
        }
    }

    // MARK: - MetalioAppList

    public func list(arguments: BotJSONValue, principal: BotGatewayPrincipal) async -> BotMCPCallResult {
        guard await isBound(botID: principal.botId) else { return Self.notBound }
        guard Self.hasOnlyKeys(arguments, allowed: []) else {
            return Self.failure("invalid_arguments", "MetalioAppList 不接受任何参数")
        }
        switch await lister() {
        case .loaded(let snap):
            return .success(Self.snapshotJSON(snap))
        case .notConnected:
            return Self.failureWithReconnect("not_connected", "尚未连接到 Metalio 墨水屏")
        case .failed(let code, let message):
            return Self.failureWithReconnect(code, message)
        }
    }

    // MARK: - MetalioAppInstall

    public func install(arguments: BotJSONValue, principal: BotGatewayPrincipal,
                        authority: BotTurnAuthority,
                        requestApproval: ApprovalRequest) async -> BotMCPCallResult {
        guard await isBound(botID: principal.botId) else { return Self.notBound }
        guard authority.isUserTurn, principal.kind != .verifier, principal.kind != .maintainer else {
            return Self.failure("permission_denied", "无线安装应用只能在用户的普通对话回合中发起")
        }
        guard Self.hasOnlyKeys(arguments, allowed: ["elfSha256", "appId", "name", "nameEn", "version", "description"]),
              case .object(let args) = arguments else {
            return Self.failure("invalid_arguments", "MetalioAppInstall 参数不合法")
        }
        guard let elfSha256 = args["elfSha256"]?.stringValue?.lowercased(),
              MetalioAppBinding.isValidSha256(elfSha256) else {
            return Self.failure("invalid_arguments", "elfSha256 必须是 64 位小写十六进制（来自 MetalioAppBuild）")
        }
        guard let appId = args["appId"]?.stringValue,
              MetalioAppBinding.isValidAppId(appId) else {
            return Self.failure("invalid_arguments", "appId 必须以小写字母开头，仅含小写字母/数字/下划线/连字符，最多 48 字符")
        }
        guard let rawName = args["name"]?.stringValue,
              MetalioAppBinding.isValidAppName(rawName, maxBytes: MetalioAppBinding.maxAppNameLength) else {
            return Self.failure("invalid_arguments", "name 必须是 1–40 字节合法应用名（不能含路径分隔符或非法字符）")
        }
        let name = rawName.trimmingCharacters(in: .whitespacesAndNewlines)
        let nameEn: String
        if let rawEn = args["nameEn"]?.stringValue?.trimmingCharacters(in: .whitespacesAndNewlines), !rawEn.isEmpty {
            guard rawEn.utf8.count <= 64 else {
                return Self.failure("invalid_arguments", "nameEn 最多 64 字节")
            }
            nameEn = rawEn
        } else {
            nameEn = appId
        }
        let version: String
        if let rawVer = args["version"]?.stringValue?.trimmingCharacters(in: .whitespacesAndNewlines), !rawVer.isEmpty {
            guard MetalioAppBinding.isValidVersion(rawVer) else {
                return Self.failure("invalid_arguments", "version 必须是 X.Y.Z 格式（如 1.0.0）")
            }
            version = rawVer
        } else {
            version = "1.0.0"
        }
        let description: String
        if let rawDesc = args["description"]?.stringValue?.trimmingCharacters(in: .whitespacesAndNewlines), !rawDesc.isEmpty {
            guard rawDesc.utf8.count <= 240 else {
                return Self.failure("invalid_arguments", "description 最多 240 字节")
            }
            description = rawDesc
        } else {
            description = name
        }

        guard let host = await connectedHost(), !host.isEmpty else {
            return Self.failureWithReconnect("not_connected", "尚未连接到 Metalio 墨水屏")
        }
        guard let cached = await buildLookup(elfSha256) else {
            return Self.failure("no_build", "未找到摘要为 \(String(elfSha256.prefix(12))) 的本地编译产物，请先调用 MetalioAppBuild")
        }
        guard !mutatingDevice else {
            return Self.failure("busy", "当前正在向 Metalio 墨水屏传输或删除应用，请稍候")
        }

        let effect = MetalioAppToolEffects.installApprovalEffect(
            host: host, name: name, appId: appId, bytes: cached.bytes, elfSha256: elfSha256)
        let approval = await requestApproval(effect)
        guard approval.allowed else {
            return Self.failure("approval_denied", approval.message ?? "用户未允许本次安装，设备 SD 卡未作任何改动")
        }

        // Re-check after approval suspension (Swift actor re-entrancy guard).
        guard !mutatingDevice else {
            return Self.failure("busy", "当前正在向 Metalio 墨水屏传输或删除应用，请稍候")
        }
        mutatingDevice = true
        defer { mutatingDevice = false }
        let req = MetalioInstallRequest(
            elfSha256: elfSha256, appId: appId, name: name,
            nameEn: nameEn, version: version, description: description)
        switch await installer(req) {
        case .installed(let targetHost, let installedName, let installedAppId, let bytes, let elapsedMs):
            return .success(.object([
                "ok": .bool(true),
                "host": .string(targetHost),
                "name": .string(installedName),
                "appId": .string(installedAppId),
                "path": .string("/metalio/e-ink/apps/\(installedName)"),
                "bytes": .number(Double(bytes)),
                "elapsedMs": .number(Double(elapsedMs)),
                "next": .string("已安装到 /metalio/e-ink/apps/\(installedName)/。退出墨水屏传输页回到首页即可看到并打开新应用。"),
            ]))
        case .notConnected:
            return Self.failureWithReconnect("not_connected", "Metalio 墨水屏连接已断开")
        case .noBuild:
            return Self.failure("no_build", "本地编译产物已过期，请重新编译")
        case .failed(let code, let message):
            return Self.failureWithReconnect(code == "install_failed" ? code : "install_failed", message)
        }
    }

    // MARK: - MetalioAppRemove

    public func remove(arguments: BotJSONValue, principal: BotGatewayPrincipal,
                       authority: BotTurnAuthority,
                       requestApproval: ApprovalRequest) async -> BotMCPCallResult {
        guard await isBound(botID: principal.botId) else { return Self.notBound }
        guard authority.isUserTurn, principal.kind != .verifier, principal.kind != .maintainer else {
            return Self.failure("permission_denied", "删除设备应用只能在用户的普通对话回合中发起")
        }
        guard Self.hasOnlyKeys(arguments, allowed: ["name"]),
              case .object(let args) = arguments,
              let rawName = args["name"]?.stringValue,
              MetalioAppBinding.isValidAppName(rawName, maxBytes: MetalioAppBinding.maxInstalledNameLength) else {
            return Self.failure("invalid_arguments", "name 必须是合法的已安装应用目录名")
        }
        let name = rawName.trimmingCharacters(in: .whitespacesAndNewlines)

        let snap: MetalioDeviceSnapshot
        switch await lister() {
        case .loaded(let s): snap = s
        case .notConnected:
            return Self.failureWithReconnect("not_connected", "尚未连接到 Metalio 墨水屏")
        case .failed(let code, let message):
            return Self.failureWithReconnect(code, message)
        }
        guard snap.apps.contains(where: { $0.name == name }) else {
            return Self.failure("app_not_found", "在 /metalio/e-ink/apps 中未找到应用「\(name)」")
        }
        guard !mutatingDevice else {
            return Self.failure("busy", "当前正在操作 Metalio 墨水屏，请稍候")
        }

        let effect = MetalioAppToolEffects.removeApprovalEffect(host: snap.host, name: name)
        let approval = await requestApproval(effect)
        guard approval.allowed else {
            return Self.failure("approval_denied", approval.message ?? "用户未允许删除，应用保持不变")
        }

        // Re-check after approval suspension (Swift actor re-entrancy guard).
        guard !mutatingDevice else {
            return Self.failure("busy", "当前正在操作 Metalio 墨水屏，请稍候")
        }
        mutatingDevice = true
        defer { mutatingDevice = false }
        switch await remover(MetalioRemoveRequest(name: name)) {
        case .removed(let host, let removedName, let deletedCount):
            return .success(.object([
                "ok": .bool(true),
                "host": .string(host),
                "name": .string(removedName),
                "deletedCount": .number(Double(deletedCount)),
            ]))
        case .notConnected:
            return Self.failureWithReconnect("not_connected", "Metalio 墨水屏连接已断开")
        case .failed(let code, let message):
            return Self.failureWithReconnect(code == "remove_failed" ? code : "remove_failed", message)
        }
    }

    // MARK: - Helpers

    private static func hasOnlyKeys(_ value: BotJSONValue, allowed: Set<String>) -> Bool {
        guard case .object(let dict) = value else { return false }
        return dict.keys.allSatisfy { allowed.contains($0) }
    }

    private static func snapshotJSON(_ snap: MetalioDeviceSnapshot) -> BotJSONValue {
        .object([
            "ok": .bool(true),
            "host": .string(snap.host),
            "transport": .string(snap.transport.rawValue),
            "sdMounted": .bool(snap.sdMounted),
            "totalBytes": .number(Double(snap.totalBytes)),
            "freeBytes": .number(Double(snap.freeBytes)),
            "appsCount": .number(Double(snap.apps.count)),
            "apps": .array(snap.apps.map {
                .object([
                    "name": .string($0.name),
                    "dir": .bool($0.isDirectory),
                    "size": .number(Double($0.sizeBytes)),
                ])
            }),
        ])
    }
}
