// SPDX-License-Identifier: MIT

import Foundation

public struct BotDeviceToolProvider: Sendable {
    public typealias Executor = @Sendable (String, BotJSONValue, BotResolvedToolCall) async throws -> BotJSONValue

    public static let tools: Set<String> = ["bluetooth.scan", "network.browse"]

    private let authorizer: BotExecutionAuthorizer
    private let executor: Executor

    public init(authorizer: BotExecutionAuthorizer, executor: @escaping Executor) {
        self.authorizer = authorizer
        self.executor = executor
    }

    public func bluetoothScan(duration: Int = 5, call: BotResolvedToolCall) async throws -> BotJSONValue {
        guard (1...15).contains(duration) else { throw BotMCPError.invalidRequest("duration must be 1…15") }
        return try await execute("bluetooth.scan", arguments: .object(["duration": .number(Double(duration))]), call: call)
    }

    public func browseNetwork(call: BotResolvedToolCall) async throws -> BotJSONValue {
        try await execute("network.browse", arguments: .object([:]), call: call)
    }

    public func execute(_ tool: String, arguments: BotJSONValue,
                        call: BotResolvedToolCall) async throws -> BotJSONValue {
        guard Self.tools.contains(tool) else { throw BotMCPError.unknownTool(tool) }
        let qualifiedName = call.attribution.name.components(separatedBy: "__").last ?? call.attribution.name
        let registeredName = qualifiedName.hasPrefix("phone.")
            ? String(qualifiedName.dropFirst(5)) : qualifiedName
        guard registeredName == tool else { throw BotMCPError.unauthorized }
        let effect = Self.discoveryEffect(for: tool)
        let argsDigest = try BotArgumentsDigest.string(for: arguments)
        let decision = await authorizer.authorizeExecution(
            principal: BotExecutionPrincipal(gateway: call.principal), effects: [effect],
            source: "bot-device-provider", argsDigest: argsDigest)
        guard decision.allowed else {
            throw BotMCPError.unavailable("device-discovery-\(decision.reason)")
        }
        let response = try await executor(tool, arguments, call)
        guard let ok = response["ok"]?.boolValue else {
            throw BotMCPError.unavailable("PhoneCapabilityBridge returned an invalid envelope")
        }
        if ok {
            guard let items = response["data"]?["items"]?.arrayValue,
                  response["data"]?["count"]?.intValue == items.count else {
                throw BotMCPError.unavailable("device discovery returned an invalid result")
            }
            for item in items where item["name"]?.stringValue == nil && item["id"]?.stringValue == nil {
                throw BotMCPError.unavailable("discovery result is not a stable device identity")
            }
        }
        return response
    }

    public static func discoveryEffect(for tool: String) -> BotToolEffect {
        BotToolEffect(
            tool: tool, operation: "device.discovery.read",
            resource: tool, target: tool, mutability: .read, policy: .ask,
            label: tool == "bluetooth.scan" ? "Scan nearby Bluetooth devices" : "Browse the local network",
            detail: "Discovery is read-only. Peripheral identifiers and service names are not paired device identities.")
    }
}

// MARK: - Conversational Device Discovery (`DiscoverDevices` -> `device_connect`, P26/P27)

public enum BotDeviceDiscoveryToolNames {
    public static let discoverDevices = "DiscoverDevices"

    public static func handles(_ name: String) -> Bool {
        name == discoverDevices
    }
}

public enum BotDeviceDiscoveryCategory: String, Codable, Sendable, CaseIterable, Hashable {
    case tv
    case ble
    case lan
}

public enum BotDeviceDiscoveryErrorCode: String, Codable, Sendable, Equatable, CaseIterable {
    case argumentsNotObject = "arguments_not_object"
    case queryNotString = "query_not_string"
    case queryTooLong = "query_too_long"
    case categoriesNotArray = "categories_not_array"
    case categoriesEmpty = "categories_empty"
    case categoryUnsupported = "category_unsupported"
    case timeoutNotInteger = "timeout_not_integer"
    case timeoutOutOfRange = "timeout_out_of_range"
}

public struct BotDeviceDiscoveryValidationError: Error, Sendable, Equatable, CustomStringConvertible {
    public let code: BotDeviceDiscoveryErrorCode
    public let message: String

    public init(_ code: BotDeviceDiscoveryErrorCode, _ message: String) {
        self.code = code
        self.message = message
    }

    public var description: String { message }
}

public enum BotDeviceConnectRoute: String, Equatable, Hashable, Identifiable, Sendable {
    case directADB = "direct_adb"
    case directBLE = "direct_ble"
    case openMetalioQR = "open_metalio_qr"
    case openLANMCPConnect = "open_lan_mcp_connect"

    public var id: String { rawValue }
}

public struct BotDeviceDiscoveryRequest: Sendable, Equatable {
    public static let maxQueryUTF16Length = 80
    public static let minTimeoutMilliseconds = 1_000
    public static let maxTimeoutMilliseconds = 10_000
    public static let defaultTimeoutMilliseconds = 4_000

    public var query: String?
    public var categories: [BotDeviceDiscoveryCategory]
    public var timeoutMilliseconds: Int

    public init(query: String? = nil,
                categories: [BotDeviceDiscoveryCategory] = [.tv, .ble, .lan],
                timeoutMilliseconds: Int = defaultTimeoutMilliseconds) {
        self.query = query
        self.categories = categories
        self.timeoutMilliseconds = timeoutMilliseconds
    }
}

public struct BotDiscoveredConnectedDevice: Codable, Sendable, Equatable {
    public var id: String
    public var name: String
    public var category: String
    public var transport: String
    public var botId: String?
    public var bound: Bool?
    public var online: Bool
    public var endpoint: String?

    public init(id: String, name: String, category: String, transport: String,
                botId: String? = nil, bound: Bool? = nil, online: Bool, endpoint: String? = nil) {
        self.id = id
        self.name = name
        self.category = category
        self.transport = transport
        self.botId = botId
        self.bound = bound
        self.online = online
        self.endpoint = endpoint
    }
}

public struct BotDiscoveredCandidateDevice: Codable, Sendable, Equatable {
    public var id: String
    public var name: String
    public var category: String
    public var transport: String
    public var address: String?
    public var port: Int?
    public var peripheralId: String?
    public var bound: Bool?
    public var online: Bool?
    public var connectable: Bool

    public init(id: String, name: String, category: String, transport: String,
                address: String? = nil, port: Int? = nil,
                peripheralId: String? = nil, bound: Bool? = nil,
                online: Bool? = nil, connectable: Bool = true) {
        self.id = id
        self.name = name
        self.category = category
        self.transport = transport
        self.address = address
        self.port = port
        self.peripheralId = peripheralId
        self.bound = bound
        self.online = online
        self.connectable = connectable
    }
}

public struct BotDeviceTroubleshootingItem: Codable, Sendable, Equatable {
    public var code: String
    public var label: String
    public var action: String?

    public init(code: String, label: String, action: String? = nil) {
        self.code = code
        self.label = label
        self.action = action
    }
}

public struct BotDeviceDiscoverySnapshot: Sendable, Equatable {
    public var connected: [BotDiscoveredConnectedDevice]
    public var candidates: [BotDiscoveredCandidateDevice]
    public var troubleshooting: [BotDeviceTroubleshootingItem]?
    public var title: String?

    public init(connected: [BotDiscoveredConnectedDevice] = [],
                candidates: [BotDiscoveredCandidateDevice] = [],
                troubleshooting: [BotDeviceTroubleshootingItem]? = nil,
                title: String? = nil) {
        self.connected = connected
        self.candidates = candidates
        self.troubleshooting = troubleshooting
        self.title = title
    }
}

public protocol BotDeviceDiscoveryHost: Sendable {
    func discover(request: BotDeviceDiscoveryRequest) async throws -> BotDeviceDiscoverySnapshot
}

public enum BotDeviceDiscoveryToolDefinitions {
    public static let all: [BotMCPToolDefinition] = [
        BotMCPToolDefinition(
            name: BotDeviceDiscoveryToolNames.discoverDevices,
            description: "Run a live read-only scan for nearby connectable devices (Android TV / ADB, Bluetooth / BLE hardware, LAN MCP / open devices), merge with already-connected device Bots, and present a native device_connect card in chat. Always runs live discovery even if a device is already bound. Never pairs or creates a Bot automatically; stop the turn after the card is presented.",
            inputSchema: .object([
                "type": .string("object"),
                "properties": .object([
                    "query": .object([
                        "type": .string("string"),
                        "description": .string("Optional user query used to rank/highlight matching devices (never skips live discovery). Max 80 UTF-16 units."),
                    ]),
                    "categories": .object([
                        "type": .string("array"),
                        "items": .object([
                            "type": .string("string"),
                            "enum": .array([.string("tv"), .string("ble"), .string("lan")]),
                        ]),
                        "description": .string("Device categories to scan live. Defaults to [\"tv\", \"ble\", \"lan\"]."),
                    ]),
                    "timeout_ms": .object([
                        "type": .string("integer"),
                        "minimum": .number(Double(BotDeviceDiscoveryRequest.minTimeoutMilliseconds)),
                        "maximum": .number(Double(BotDeviceDiscoveryRequest.maxTimeoutMilliseconds)),
                        "description": .string("Live scan budget in milliseconds (1000..10000, default 4000)."),
                    ]),
                ]),
                "additionalProperties": .bool(false),
            ])
        ),
    ]
}

public enum BotDeviceConnectCardBuilder {
    public static let defaultTitle = "发现附近设备"
    public static let presentedText = "已显示附近设备卡片；回合应在此结束，等待用户选择。"
    public static let maxConnected = 16
    public static let maxCandidates = 16
    public static let maxTroubleshooting = 4
    public static let maxTroubleshootingLabelLength = 32

    public static let allowedCategories: Set<String> = [
        "tv", "ble", "lan", "board", "metalio",
    ]
    public static let allowedTransports: Set<String> = [
        "adb", "ble", "lan_mcp", "open_device",
    ]
    public static let allowedTroubleshootingActions: Set<String> = [
        "open_manual_adb", "open_discover", "open_ble_settings", "rescan",
    ]
    public static let allowedCardKeys: Set<String> = [
        "cardType", "title", "fallbackText", "cardKey", "query",
        "scannedCategories", "connected", "candidates", "troubleshooting",
    ]

    /// Strict supported-protocol-only BLE hardware filter (req #257).
    /// Returns the normalized device category (`"board"`, `"metalio"`,
    /// or `"ble"` for verified PhoneDSH Link peripherals), or `nil` for unsupported
    /// generic nearby BLE peripherals (e.g. headphones, watches, `BH1098_BLE_YZ`).
    public static func supportedBLECategory(
        name: String,
        linkDeviceID: String = "",
        linkToolCount: Int = 0
    ) -> String? {
        let lower = name.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if lower.hasPrefix("tonolink") || lower.hasPrefix("phoneagent") || lower.contains("xiaozhi") {
            return "board"
        }
        if lower.hasPrefix("metalio") {
            return "metalio"
        }
        if lower.hasPrefix("pdsh") || !linkDeviceID.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || linkToolCount > 0 {
            return "ble"
        }
        return nil
    }

    /// Strict supported-protocol-only TV/ADB filter (req #257).
    /// Accepts only verified Android TV / ADB endpoints; rejects generic Cast/AirPlay/Roku/unknown hosts.
    public static func isSupportedADBTV(
        kind: String,
        hasADBPort: Bool,
        hasADBBonjour: Bool,
        isAuthorizedOrRemembered: Bool
    ) -> Bool {
        if isAuthorizedOrRemembered || hasADBPort || hasADBBonjour {
            return true
        }
        return kind == "android-tv"
    }

    /// Classifies a LAN mDNS/HTTP candidate into its concrete PhoneDSH hardware category & transport.
    /// Ensures Metalio E-Ink (`metalio-*.local` / `Metalio*`)
    /// is surfaced as `open_device` rather than generic `lan_mcp` (req #267).
    public static func classifyLANCandidate(
        name: String,
        host: String
    ) -> (category: String, transport: String) {
        let lowerName = name.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let lowerHost = host.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if lowerName.contains("metalio") || lowerHost.hasPrefix("metalio") || lowerHost.contains("metalio") {
            return ("metalio", "open_device")
        }
        return ("lan", "lan_mcp")
    }

    /// Resolves the tap-「连接」action route for any discovered candidate.
    /// Never falls back to a dead-end text error; QR/credential-paired devices route directly
    /// into their dedicated connection / QR scanner flow (req #267).
    public static func connectRoute(
        category: String,
        transport: String,
        name: String = "",
        address: String? = nil
    ) -> BotDeviceConnectRoute {
        let cat = category.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let trans = transport.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if trans == "adb" {
            return .directADB
        }
        if trans == "ble" {
            return .directBLE
        }
        if cat == "metalio" {
            return .openMetalioQR
        }
        let inferred = classifyLANCandidate(name: name, host: address ?? "")
        if inferred.category == "metalio" {
            return .openMetalioQR
        }
        return .openLANMCPConnect
    }

    public static func parseRequest(_ arguments: BotJSONValue) throws -> BotDeviceDiscoveryRequest {
        guard case .object(let object) = arguments else {
            throw BotDeviceDiscoveryValidationError(.argumentsNotObject, "arguments must be an object")
        }
        var query: String?
        if let rawQuery = object["query"], rawQuery != .null {
            guard case .string(let text) = rawQuery else {
                throw BotDeviceDiscoveryValidationError(.queryNotString, "query 必须是字符串。")
            }
            let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
            if trimmed.utf16.count > BotDeviceDiscoveryRequest.maxQueryUTF16Length {
                throw BotDeviceDiscoveryValidationError(.queryTooLong, "query 最多 \(BotDeviceDiscoveryRequest.maxQueryUTF16Length) 字。")
            }
            if !trimmed.isEmpty { query = trimmed }
        }

        var categories: [BotDeviceDiscoveryCategory] = [.tv, .ble, .lan]
        if let rawCategories = object["categories"], rawCategories != .null {
            guard case .array(let items) = rawCategories else {
                throw BotDeviceDiscoveryValidationError(.categoriesNotArray, "categories 必须是数组。")
            }
            guard !items.isEmpty else {
                throw BotDeviceDiscoveryValidationError(.categoriesEmpty, "categories 必须是非空数组。")
            }
            var parsed: [BotDeviceDiscoveryCategory] = []
            for item in items {
                guard case .string(let raw) = item,
                      let category = BotDeviceDiscoveryCategory(rawValue: raw.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()) else {
                    throw BotDeviceDiscoveryValidationError(.categoryUnsupported, "categories 仅支持 tv、ble、lan。")
                }
                if !parsed.contains(category) {
                    parsed.append(category)
                }
            }
            categories = parsed
        }

        var timeout = BotDeviceDiscoveryRequest.defaultTimeoutMilliseconds
        if let rawTimeout = object["timeout_ms"], rawTimeout != .null {
            guard case .number(let value) = rawTimeout,
                  value.isFinite, value.rounded() == value else {
                throw BotDeviceDiscoveryValidationError(.timeoutNotInteger, "timeout_ms 必须是整数。")
            }
            let intValue = Int(value)
            guard (BotDeviceDiscoveryRequest.minTimeoutMilliseconds...BotDeviceDiscoveryRequest.maxTimeoutMilliseconds)
                .contains(intValue) else {
                throw BotDeviceDiscoveryValidationError(.timeoutOutOfRange, "timeout_ms 必须在 1000–10000 之间。")
            }
            timeout = intValue
        }

        return BotDeviceDiscoveryRequest(
            query: query,
            categories: categories,
            timeoutMilliseconds: timeout)
    }

    /// Validates a raw `device_connect` card payload against the closed schema keys
    /// and required `cardType`/`fallbackText` invariants (`spec/bot/v1/card-payload.schema.json`).
    public static func validateCardPayload(_ value: BotJSONValue) -> Bool {
        guard case .object(let object) = value else { return false }
        guard object["cardType"]?.stringValue == BotWidgetCardType.deviceConnect.rawValue else { return false }
        guard let fallback = object["fallbackText"]?.stringValue,
              !fallback.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return false }
        for key in object.keys where !allowedCardKeys.contains(key) {
            return false
        }
        if let cardKey = object["cardKey"]?.stringValue, cardKey.utf16.count > 64 {
            return false
        }
        return true
    }

    public static func buildFallbackText(
        connected: [BotDiscoveredConnectedDevice],
        candidates: [BotDiscoveredCandidateDevice]
    ) -> String {
        func summarize(_ names: [String]) -> String {
            let shown = names.prefix(4).joined(separator: "、")
            return names.count > 4 ? "\(shown) 等 \(names.count) 台" : shown
        }
        let connectedNames = connected.map(\.name).filter { !$0.isEmpty }
        let candidateNames = candidates.map(\.name).filter { !$0.isEmpty }
        switch (!connectedNames.isEmpty, !candidateNames.isEmpty) {
        case (true, true):
            return "已连接 \(summarize(connectedNames))；发现附近设备：\(summarize(candidateNames))。"
        case (true, false):
            return "已连接 \(summarize(connectedNames))；暂未发现附近新设备。"
        case (false, true):
            return "发现附近设备：\(summarize(candidateNames))。"
        case (false, false):
            return "暂未发现附近新设备。"
        }
    }

    public static func defaultTroubleshooting(
        for categories: [BotDeviceDiscoveryCategory]
    ) -> [BotDeviceTroubleshootingItem] {
        let set = Set(categories)
        var items: [BotDeviceTroubleshootingItem] = []
        if set.contains(.ble) {
            items.append(BotDeviceTroubleshootingItem(
                code: "bluetooth",
                label: "确认设备已开机并开启手机蓝牙"))
        }
        if set.contains(.tv) || set.contains(.lan) {
            items.append(BotDeviceTroubleshootingItem(
                code: "same_wifi",
                label: "确认与手机连接同一 Wi-Fi 并开启网络调试"))
        }
        if set.contains(.tv) {
            items.append(BotDeviceTroubleshootingItem(
                code: "manual_ip",
                label: "手动输入 IP 连接",
                action: "open_manual_adb"))
        }
        items.append(BotDeviceTroubleshootingItem(
            code: "rescan",
            label: "重新扫描",
            action: "rescan"))
        return Array(items.prefix(maxTroubleshooting))
    }

    public static func merge(
        connected rawConnected: [BotDiscoveredConnectedDevice],
        candidates rawCandidates: [BotDiscoveredCandidateDevice],
        query: String?
    ) -> (connected: [BotDiscoveredConnectedDevice], candidates: [BotDiscoveredCandidateDevice]) {
        // Deduplicate connected by id (preferring online over offline).
        var connectedOrder: [String] = []
        var connectedByID: [String: BotDiscoveredConnectedDevice] = [:]
        for item in rawConnected {
            let key = item.id.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !key.isEmpty else { continue }
            if let existing = connectedByID[key] {
                if !existing.online && item.online {
                    connectedByID[key] = item
                }
            } else {
                connectedOrder.append(key)
                connectedByID[key] = item
            }
        }
        var connected = connectedOrder.compactMap { connectedByID[$0] }

        // Build lookup sets for already-bound ONLINE devices so live scan hits for
        // bound+online devices merge cleanly into `connected[]` instead of duplicating
        // as unbound candidates. Bound-but-offline devices stay in `connected[]`
        // (`online: false`) while a rediscovered live hit remains connectable.
        var onlineIDs: Set<String> = []
        var onlineEndpoints: Set<String> = []
        var onlineLANHosts: Set<String> = []
        for item in connected where item.online {
            onlineIDs.insert(item.id.lowercased())
            if let endpoint = item.endpoint?.trimmingCharacters(in: .whitespacesAndNewlines).lowercased(),
               !endpoint.isEmpty {
                onlineEndpoints.insert(endpoint)
            }
            if isHostDedupedLANDevice(category: item.category, transport: item.transport) {
                if let host = normalizedLANHost(from: item.endpoint) {
                    onlineLANHosts.insert(host)
                }
                if let idHost = normalizedLANHost(from: item.id) {
                    onlineLANHosts.insert(idHost)
                }
            }
        }

        // Deduplicate candidates by id without collapsing distinct devices of the same type.
        var seenCandidateIDs: Set<String> = []
        var candidates: [BotDiscoveredCandidateDevice] = []
        for candidate in rawCandidates {
            let id = candidate.id.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !id.isEmpty else { continue }
            let loweredID = id.lowercased()
            guard seenCandidateIDs.insert(loweredID).inserted else { continue }

            let candidateEndpoint: String? = {
                guard let address = candidate.address?.trimmingCharacters(in: .whitespacesAndNewlines),
                      !address.isEmpty else { return nil }
                if let port = candidate.port, port > 0 {
                    return "\(address.lowercased()):\(port)"
                }
                return address.lowercased()
            }()
            let peripheralLower = candidate.peripheralId?
                .trimmingCharacters(in: .whitespacesAndNewlines).lowercased()

            let matchesOnlineLANHost: Bool = {
                guard isHostDedupedLANDevice(category: candidate.category, transport: candidate.transport) else {
                    return false
                }
                if let addrHost = normalizedLANHost(from: candidate.address), onlineLANHosts.contains(addrHost) {
                    return true
                }
                if let idHost = normalizedLANHost(from: candidate.id), onlineLANHosts.contains(idHost) {
                    return true
                }
                return false
            }()

            let matchesOnlineBound = onlineIDs.contains(loweredID)
                || (candidateEndpoint.map { onlineEndpoints.contains($0) } ?? false)
                || (peripheralLower.map { !$0.isEmpty && (onlineIDs.contains($0) || onlineIDs.contains("gatt:\($0)")) } ?? false)
                || matchesOnlineLANHost
            if matchesOnlineBound {
                continue
            }
            candidates.append(candidate)
        }

        if let query = query?.trimmingCharacters(in: .whitespacesAndNewlines), !query.isEmpty {
            let needle = query.lowercased()
            connected = stablePartition(connected) { device in
                matches(query: needle, values: [device.name, device.category, device.endpoint ?? "", device.id])
            }
            candidates = stablePartition(candidates) { device in
                matches(query: needle, values: [device.name, device.category, device.address ?? "", device.id])
            }
        }

        return (Array(connected.prefix(maxConnected)), Array(candidates.prefix(maxCandidates)))
    }

    public static func buildCard(
        request: BotDeviceDiscoveryRequest,
        snapshot: BotDeviceDiscoverySnapshot,
        cardKey: String? = nil
    ) throws -> BotJSONValue {
        let title = (snapshot.title?.trimmingCharacters(in: .whitespacesAndNewlines)).flatMap {
            $0.isEmpty ? nil : $0
        } ?? defaultTitle

        let merged = merge(
            connected: snapshot.connected,
            candidates: snapshot.candidates,
            query: request.query)

        let connectedJSON = try merged.connected.map(encodeConnected)
        let candidatesJSON = try merged.candidates.map(encodeCandidate)
        let fallbackText = buildFallbackText(connected: merged.connected, candidates: merged.candidates)

        var card: [String: BotJSONValue] = [
            "cardType": .string(BotWidgetCardType.deviceConnect.rawValue),
            "title": .string(title),
            "fallbackText": .string(fallbackText),
            "scannedCategories": .array(request.categories.map { .string($0.rawValue) }),
            "connected": .array(connectedJSON),
            "candidates": .array(candidatesJSON),
        ]
        if let rawKey = cardKey?.trimmingCharacters(in: .whitespacesAndNewlines), !rawKey.isEmpty {
            guard rawKey.utf16.count <= 64 else {
                throw BotCardPayloadError.invalid("cardKey 最多 64 字且不能为空。")
            }
            card["cardKey"] = .string(rawKey)
        }
        if let query = request.query, !query.isEmpty {
            card["query"] = .string(query)
        }

        let hostTroubleshooting = snapshot.troubleshooting ?? []
        if candidatesJSON.isEmpty {
            var combined: [BotDeviceTroubleshootingItem] = []
            var seenCodes: Set<String> = []
            for item in hostTroubleshooting {
                let code = item.code.trimmingCharacters(in: .whitespacesAndNewlines)
                if !code.isEmpty, seenCodes.insert(code).inserted {
                    combined.append(item)
                }
            }
            for item in defaultTroubleshooting(for: request.categories) {
                if seenCodes.insert(item.code).inserted {
                    combined.append(item)
                }
            }
            let normalized = try Array(combined.prefix(maxTroubleshooting)).map(encodeTroubleshooting)
            if !normalized.isEmpty {
                card["troubleshooting"] = .array(normalized)
            }
        } else if !hostTroubleshooting.isEmpty {
            let normalized = try Array(hostTroubleshooting.prefix(maxTroubleshooting)).map(encodeTroubleshooting)
            if !normalized.isEmpty {
                card["troubleshooting"] = .array(normalized)
            }
        }

        return .object(card)
    }

    private static func encodeConnected(_ item: BotDiscoveredConnectedDevice) throws -> BotJSONValue {
        let id = item.id.trimmingCharacters(in: .whitespacesAndNewlines)
        let name = item.name.trimmingCharacters(in: .whitespacesAndNewlines)
        let botId = item.botId?.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !id.isEmpty else { throw BotCardPayloadError.invalid("connected[].id 不能为空。") }
        guard !name.isEmpty else { throw BotCardPayloadError.invalid("connected[].name 不能为空。") }
        guard allowedCategories.contains(item.category) else {
            throw BotCardPayloadError.invalid("connected[].category 不合法：\(item.category)")
        }
        guard allowedTransports.contains(item.transport) else {
            throw BotCardPayloadError.invalid("connected[].transport 不合法：\(item.transport)")
        }
        var object: [String: BotJSONValue] = [
            "id": .string(id),
            "name": .string(name),
            "category": .string(item.category),
            "transport": .string(item.transport),
            "online": .bool(item.online),
        ]
        if let botId, !botId.isEmpty {
            object["botId"] = .string(botId)
        }
        if let bound = item.bound {
            object["bound"] = .bool(bound)
        }
        if let endpoint = item.endpoint?.trimmingCharacters(in: .whitespacesAndNewlines), !endpoint.isEmpty {
            object["endpoint"] = .string(endpoint)
        }
        return .object(object)
    }

    private static func encodeCandidate(_ item: BotDiscoveredCandidateDevice) throws -> BotJSONValue {
        let id = item.id.trimmingCharacters(in: .whitespacesAndNewlines)
        let name = item.name.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !id.isEmpty else { throw BotCardPayloadError.invalid("candidates[].id 不能为空。") }
        guard !name.isEmpty else { throw BotCardPayloadError.invalid("candidates[].name 不能为空。") }
        guard allowedCategories.contains(item.category) else {
            throw BotCardPayloadError.invalid("candidates[].category 不合法：\(item.category)")
        }
        guard allowedTransports.contains(item.transport) else {
            throw BotCardPayloadError.invalid("candidates[].transport 不合法：\(item.transport)")
        }
        var object: [String: BotJSONValue] = [
            "id": .string(id),
            "name": .string(name),
            "category": .string(item.category),
            "transport": .string(item.transport),
            "connectable": .bool(item.connectable),
        ]
        if let address = item.address?.trimmingCharacters(in: .whitespacesAndNewlines), !address.isEmpty {
            object["address"] = .string(address)
        }
        if let port = item.port, port > 0 {
            object["port"] = .number(Double(port))
        }
        if let peripheralId = item.peripheralId?.trimmingCharacters(in: .whitespacesAndNewlines),
           !peripheralId.isEmpty {
            object["peripheralId"] = .string(peripheralId)
        }
        if let bound = item.bound {
            object["bound"] = .bool(bound)
        }
        if let online = item.online {
            object["online"] = .bool(online)
        }
        return .object(object)
    }

    private static func encodeTroubleshooting(_ item: BotDeviceTroubleshootingItem) throws -> BotJSONValue {
        let code = item.code.trimmingCharacters(in: .whitespacesAndNewlines)
        let label = item.label.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !code.isEmpty else { throw BotCardPayloadError.invalid("troubleshooting[].code 不能为空。") }
        guard !label.isEmpty else { throw BotCardPayloadError.invalid("troubleshooting[].label 不能为空。") }
        guard label.count <= maxTroubleshootingLabelLength else {
            throw BotCardPayloadError.invalid("troubleshooting[].label 最多 \(maxTroubleshootingLabelLength) 字。")
        }
        var object: [String: BotJSONValue] = [
            "code": .string(code),
            "label": .string(label),
        ]
        if let action = item.action?.trimmingCharacters(in: .whitespacesAndNewlines), !action.isEmpty {
            guard allowedTroubleshootingActions.contains(action) else {
                throw BotCardPayloadError.invalid("troubleshooting[].action 不合法：\(action)")
            }
            object["action"] = .string(action)
        }
        return .object(object)
    }

    /// Extracts a normalized lowercase hostname from a raw host, host:port, URL, or
    /// prefixed device id (`metalio:...`, `lan:...`) for host-level dedup (#273).
    public static func normalizedLANHost(from raw: String?) -> String? {
        guard let raw else { return nil }
        var text = raw.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard !text.isEmpty else { return nil }
        for prefix in ["metalio:", "lan:"] {
            if text.hasPrefix(prefix) {
                text = String(text.dropFirst(prefix.count))
                break
            }
        }
        text = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { return nil }
        if text.contains("://"), let host = URL(string: text)?.host?.lowercased(), !host.isEmpty {
            return host.hasSuffix(".") ? String(host.dropLast()) : host
        }
        if let slash = text.firstIndex(of: "/") {
            text = String(text[..<slash])
        }
        if text.hasPrefix("[") {
            if let close = text.firstIndex(of: "]") {
                let ipv6 = String(text[text.index(after: text.startIndex)..<close])
                return ipv6.isEmpty ? nil : ipv6
            }
        } else if let colon = text.lastIndex(of: ":"),
                  text[text.index(after: colon)...].allSatisfy(\.isNumber) {
            text = String(text[..<colon])
        }
        if text.hasSuffix(".") {
            text.removeLast()
        }
        return text.isEmpty ? nil : text
    }

    private static func isHostDedupedLANDevice(category: String, transport: String) -> Bool {
        let cat = category.lowercased()
        let trans = transport.lowercased()
        return cat == "metalio" || cat == "lan"
            || trans == "open_device" || trans == "lan_mcp"
    }

    private static func stablePartition<T>(_ items: [T], by predicate: (T) -> Bool) -> [T] {
        var matched: [T] = []
        var rest: [T] = []
        for item in items {
            if predicate(item) { matched.append(item) } else { rest.append(item) }
        }
        return matched + rest
    }

    private static func matches(query needle: String, values: [String]) -> Bool {
        if values.contains(where: { $0.lowercased().contains(needle) }) { return true }
        let tokens = needle.split(whereSeparator: { $0.isWhitespace }).map(String.init)
        guard tokens.count > 1 else { return false }
        return tokens.contains { token in
            values.contains(where: { $0.lowercased().contains(token) })
        }
    }
}
