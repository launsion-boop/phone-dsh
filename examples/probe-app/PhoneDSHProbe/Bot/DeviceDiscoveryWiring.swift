// SPDX-License-Identifier: MIT

import Foundation
import PhoneDSHBot
import ProbeKit
#if canImport(PhoneDSHADB)
import PhoneDSHADB
#endif
#if canImport(PhoneDSHBLE)
import PhoneDSHBLE
#endif
#if canImport(PhoneDSHLAN)
import PhoneDSHLAN
#endif

/// Live `BotDeviceDiscoveryHost` for the iOS Probe app (`spec/bot/v1/tool-contracts.md` §12).
/// Runs real live discovery across requested categories (`tv`, `ble`, `lan`), reports `connected[]`
/// strictly from live active connections (`bound` ≠ `connected`), and never auto-pairs or creates a Bot.
final class DeviceDiscoveryWiring: BotDeviceDiscoveryHost, @unchecked Sendable {
    private let profileStore: BotProfileStore

    init(profileStore: BotProfileStore) {
        self.profileStore = profileStore
    }

    func discover(request: BotDeviceDiscoveryRequest) async throws -> BotDeviceDiscoverySnapshot {
        let categories = Set(request.categories)
        let budgetMs = max(1_000, min(request.timeoutMilliseconds, 10_000))

        async let connectedTask = collectLiveConnectedDevices()
        async let tvTask: [BotDiscoveredCandidateDevice] = categories.contains(.tv)
            ? scanTVs(budgetMs: budgetMs)
            : []
        async let bleTask: [BotDiscoveredCandidateDevice] = categories.contains(.ble)
            ? scanBLE(budgetMs: min(budgetMs, 3_000))
            : []
        async let lanTask: [BotDiscoveredCandidateDevice] = categories.contains(.lan)
            ? scanLAN(budgetMs: min(budgetMs, 3_000))
            : []

        let connected = await connectedTask
        let candidates = await tvTask + bleTask + lanTask
        return BotDeviceDiscoverySnapshot(connected: connected, candidates: candidates)
    }

    /// Collects ONLY devices with an active live transport or session (`spec/bot/v1/cards.md` §10).
    /// Offline bound Bots are NOT placed in `connected[]`; if rediscovered live, they appear as
    /// reconnectable `candidates[]`.
    private func collectLiveConnectedDevices() async -> [BotDiscoveredConnectedDevice] {
        let roster = (try? await profileStore.roster())?.bots ?? []
        let botsByID = Dictionary(uniqueKeysWithValues: roster.map { ($0.id, $0) })
        #if canImport(PhoneDSHBLE) && canImport(UIKit)
        return await MainActor.run {
            let registry = DeviceBotRegistry.shared
            var items: [BotDiscoveredConnectedDevice] = []
            var seenIDs: Set<String> = []

            // 1. Live connected BLE devices from `BLEDeviceStore.shared`.
            for device in BLEDeviceStore.shared.devices where device.state == "已连接" {
                let category = BotDeviceConnectCardBuilder.supportedBLECategory(
                    name: device.name,
                    linkDeviceID: device.linkDeviceID,
                    linkToolCount: device.linkTools.count
                ) ?? "ble"
                let lookupKeys: [String] = [
                    device.linkDeviceID.trimmingCharacters(in: .whitespacesAndNewlines),
                    device.linkIdentity.trimmingCharacters(in: .whitespacesAndNewlines),
                    "gatt:\(device.id.uuidString.lowercased())",
                ].filter { !$0.isEmpty }
                let boundBotID = lookupKeys.compactMap { registry.botID(forDevice: $0) }.first
                let key = lookupKeys.first ?? "ble:\(device.id.uuidString)"
                let lowered = key.lowercased()
                guard seenIDs.insert(lowered).inserted else { continue }
                let name = boundBotID.flatMap { botsByID[$0]?.name } ?? device.name
                items.append(
                    BotDiscoveredConnectedDevice(
                        id: key,
                        name: name,
                        category: category,
                        transport: "ble",
                        botId: boundBotID,
                        bound: boundBotID != nil,
                        online: true
                    )
                )
            }

            // 2. Live online device sessions published by `DeviceSessionCoordinator.shared`.
            for onlineDevice in DeviceSessionCoordinator.shared.onlineDevices {
                let key = onlineDevice.deviceID
                let lowered = key.lowercased()
                guard seenIDs.insert(lowered).inserted else { continue }
                let boundBotID = registry.botID(forDevice: key)
                let (category, transport) = classifyBoundKey(lowered)
                let name = boundBotID.flatMap { botsByID[$0]?.name } ?? onlineDevice.displayName
                items.append(
                    BotDiscoveredConnectedDevice(
                        id: key,
                        name: name,
                        category: category,
                        transport: transport,
                        botId: boundBotID,
                        bound: boundBotID != nil,
                        online: true
                    )
                )
            }

            return items
        }
        #else
        return []
        #endif
    }

    private func classifyBoundKey(_ lowerKey: String) -> (category: String, transport: String) {
        if lowerKey.hasPrefix("adb:") || lowerKey.hasPrefix("tv:") {
            return ("tv", "adb")
        }
        if lowerKey.hasPrefix("tonolink:") {
            return ("board", "ble")
        }
        if lowerKey.hasPrefix("metalio:") {
            return ("metalio", "open_device")
        }
        if lowerKey.hasPrefix("lan:") {
            return ("lan", "lan_mcp")
        }
        return ("ble", "ble")
    }

    private func scanTVs(budgetMs: Int) async -> [BotDiscoveredCandidateDevice] {
        #if canImport(PhoneDSHADB)
        let hosts = tvLocalSubnetHosts()
        guard !hosts.isEmpty else { return [] }
        let config = TVDiscoveryConfig(
            ports: TVDiscoveryConfig.default.ports,
            concurrency: TVDiscoveryConfig.default.concurrency,
            connectTimeout: TVDiscoveryConfig.default.connectTimeout,
            overallTimeout: .milliseconds(budgetMs),
            bonjourTypes: TVDiscoveryConfig.default.bonjourTypes,
            bonjourDuration: .milliseconds(min(budgetMs, 2_000))
        )
        let engine = TVDiscoveryEngine(config: config)
        let found = await engine.scan(hosts: hosts)
        return found.compactMap { candidate -> BotDiscoveredCandidateDevice? in
            let hasADBPort = DeviceDiscoveryCoordinator.hasADBPortEvidence(candidate)
            let hasADBBonjour = candidate.evidence.contains { evidence in
                if case .bonjour(let type) = evidence {
                    return type.lowercased().contains("adb")
                }
                return false
            }
            let authorized = candidate.authorization == .granted
            guard BotDeviceConnectCardBuilder.isSupportedADBTV(
                kind: candidate.kind.rawValue,
                hasADBPort: hasADBPort,
                hasADBBonjour: hasADBBonjour,
                isAuthorizedOrRemembered: authorized
            ) else { return nil }
            return BotDiscoveredCandidateDevice(
                id: "tv:\(candidate.id)",
                name: candidate.displayName.isEmpty ? candidate.host : candidate.displayName,
                category: "tv",
                transport: "adb",
                address: candidate.host,
                port: Int(candidate.port),
                online: true,
                connectable: true
            )
        }
        #else
        return []
        #endif
    }

    private func scanBLE(budgetMs: Int) async -> [BotDiscoveredCandidateDevice] {
        #if canImport(PhoneDSHBLE)
        let wasScanning = await MainActor.run {
            let store = BLEDeviceStore.shared
            let active = store.scanning
            if !active { store.scan() }
            return active
        }
        try? await Task.sleep(nanoseconds: UInt64(max(500, min(budgetMs, 2_500))) * 1_000_000)
        return await MainActor.run {
            let store = BLEDeviceStore.shared
            let snapshot = store.devices
            if !wasScanning { store.stopScan() }
            #if canImport(UIKit)
            let registry = DeviceBotRegistry.shared
            #endif
            return snapshot.compactMap { dev in
                guard let category = BotDeviceConnectCardBuilder.supportedBLECategory(
                    name: dev.name,
                    linkDeviceID: dev.linkDeviceID,
                    linkToolCount: dev.linkTools.count
                ) else { return nil }
                #if canImport(UIKit)
                let isBound = (!dev.linkDeviceID.isEmpty && registry.botID(forDevice: dev.linkDeviceID) != nil)
                    || registry.botID(forDevice: "gatt:\(dev.id.uuidString.lowercased())") != nil
                #else
                let isBound = false
                #endif
                return BotDiscoveredCandidateDevice(
                    id: "ble:\(dev.id.uuidString)",
                    name: dev.name,
                    category: category,
                    transport: "ble",
                    peripheralId: dev.id.uuidString,
                    bound: isBound ? true : nil,
                    online: true,
                    connectable: true
                )
            }
        }
        #else
        return []
        #endif
    }

    private func scanLAN(budgetMs: Int) async -> [BotDiscoveredCandidateDevice] {
        #if canImport(PhoneDSHLAN)
        let discovery = await MainActor.run {
            let instance = LANDeviceDiscovery()
            instance.start()
            return instance
        }
        try? await Task.sleep(nanoseconds: UInt64(max(500, min(budgetMs, 2_500))) * 1_000_000)
        return await MainActor.run {
            let found = discovery.candidates
            discovery.stop()
            return found.map { item in
                let host = item.url.host ?? ""
                let port = item.url.port ?? (item.url.scheme == "https" ? 443 : 80)
                let classified = BotDeviceConnectCardBuilder.classifyLANCandidate(name: item.name, host: host)
                return BotDiscoveredCandidateDevice(
                    id: "lan:\(item.id)",
                    name: item.name,
                    category: classified.category,
                    transport: classified.transport,
                    address: host.isEmpty ? nil : host,
                    port: port,
                    online: true,
                    connectable: true
                )
            }
        }
        #else
        return []
        #endif
    }
}

// MARK: - App-side live discovery coordinator

#if canImport(PhoneDSHBLE) && canImport(UIKit) && !PDSH_PROBE_HOSTLESS_TESTS
import Foundation
import Observation
import PhoneDSHBLE
import PhoneDSHLAN

/// Connection phase of one `附近设备` candidate or bound unit row.
enum DeviceConnectPhase: Equatable {
    case idle
    case connecting(String)
    case connected(botID: String?)
    case failed(String)

    var isBusy: Bool {
        if case .connecting = self { return true }
        return false
    }
}

/// Shared App-side device discovery & pairing coordinator backing the
/// `发现 → 设备` top `附近设备` section, the per-category inline scans and the
/// Main Bot bindings. Always runs real live discovery and never auto-pairs or
/// creates a Bot until the user taps `连接`.
@MainActor
@Observable
final class DeviceDiscoveryCoordinator {
    static let shared = DeviceDiscoveryCoordinator()

    private(set) var scanning = false
    private(set) var nearbyCandidates: [BotDiscoveredCandidateDevice] = []
    private(set) var connectedDevices: [BotDiscoveredConnectedDevice] = []
    private(set) var connectStates: [String: DeviceConnectPhase] = [:]

    /// True while any candidate is mid-connect. Background rescans skip this
    /// window: a 254-host × 9-port probe competing with the TV's own TCP
    /// connect made that connect miss its 5 s window (21:25 log).
    var isConnectingAny: Bool { connectStates.values.contains { $0.isBusy } }

    @ObservationIgnored private var discoverScanTask: Task<Void, Never>?
    @ObservationIgnored private var lanDiscovery = LANDeviceDiscovery()
    @ObservationIgnored private var connectTasks: [String: Task<Void, Never>] = [:]
    @ObservationIgnored private var activeScanCount = 0

    private init() {}

    /// Distinct bound Device Bot IDs present in the current Bot roster.
    var boundDeviceCount: Int {
        let rosterIDs = Set(BotProductionHub.shared.roster?.bots.map(\.id) ?? [])
        let boundIDs = Set(collectConnectedDevices().map(\.botId))
        if rosterIDs.isEmpty { return boundIDs.count }
        return boundIDs.intersection(rosterIDs).count
    }

    /// Number of currently online bound/connected devices.
    var onlineDeviceCount: Int {
        collectConnectedDevices().filter(\.online).count
    }

    func isDeviceBot(_ botID: String) -> Bool {
        !DeviceBotRegistry.shared.boundKeys(forBot: botID).isEmpty
    }

    func refreshConnectedDevices() {
        let merged = BotDeviceConnectCardBuilder.merge(
            connected: collectConnectedDevices(),
            candidates: nearbyCandidates,
            query: nil
        )
        connectedDevices = merged.connected
        nearbyCandidates = merged.candidates
    }

    /// Auto-scan entry for `发现 → 设备`. Stops cleanly on disappear.
    func startDiscoverPageScan() {
        discoverScanTask?.cancel()
        connectedDevices = collectConnectedDevices()
        scanning = true
        discoverScanTask = Task { @MainActor [weak self] in
            guard let self else { return }
            let snapshot = await self.performLiveScan(
                request: BotDeviceDiscoveryRequest(
                    query: nil,
                    categories: [.tv, .ble, .lan],
                    timeoutMilliseconds: 4_500
                )
            )
            guard !Task.isCancelled else { return }
            let merged = BotDeviceConnectCardBuilder.merge(
                connected: snapshot.connected,
                candidates: snapshot.candidates,
                query: nil
            )
            self.connectedDevices = merged.connected
            self.nearbyCandidates = merged.candidates
            self.scanning = false
            self.discoverScanTask = nil
        }
    }

    func stopDiscoverPageScan() {
        discoverScanTask?.cancel()
        discoverScanTask = nil
        if activeScanCount == 0 {
            scanning = false
            BLEDeviceStore.shared.stopScan()
            lanDiscovery.stop()
        }
    }

    /// Executes real parallel live discovery across requested categories and merges the
    /// result with bound devices from `DeviceBotRegistry`.
    func performLiveScan(request: BotDeviceDiscoveryRequest) async -> BotDeviceDiscoverySnapshot {
        activeScanCount += 1
        scanning = true
        defer {
            activeScanCount = max(0, activeScanCount - 1)
            if activeScanCount == 0 && discoverScanTask == nil {
                scanning = false
            }
        }

        let categories = Set(request.categories)
        let budgetMs = min(max(request.timeoutMilliseconds, 1_000), 10_000)

        let bleStore = BLEDeviceStore.shared
        let startedBLE = categories.contains(.ble) && !bleStore.scanning
        if startedBLE {
            bleStore.scan()
        }

        let startedLAN = categories.contains(.lan) && !lanDiscovery.scanning
        if startedLAN {
            lanDiscovery.start()
        }

        var tvCandidates: [BotDiscoveredCandidateDevice] = []
        var liveOnlineTVEndpoints: Set<String> = []

        #if canImport(PhoneDSHADB)
        if categories.contains(.tv) {
            let tvBudget = min(budgetMs, 4_500)
            let config = TVDiscoveryConfig(
                connectTimeout: .milliseconds(900),
                overallTimeout: .milliseconds(tvBudget),
                bonjourDuration: .milliseconds(min(tvBudget, 2_500))
            )
            let engine = TVDiscoveryEngine(config: config)
            let subnetHosts = tvLocalSubnetHosts()
            // A TV remembered on another network (e.g. last week's 192.168.31.x)
            // can never answer here; offering it only invites a 5 s timeout.
            let localHosts = Set(subnetHosts)
            let remembered = Self.rememberedTVCandidates().filter {
                localHosts.isEmpty || localHosts.contains($0.host)
            }
            let found = await engine.scan(hosts: subnetHosts, remembered: remembered)
            for candidate in found {
                let isLiveHit = candidate.evidence.contains { evidence in
                    switch evidence {
                    case .port, .bonjour: return true
                    case .remembered: return false
                    }
                }
                if isLiveHit {
                    liveOnlineTVEndpoints.insert("\(candidate.host):\(candidate.port)".lowercased())
                }
                guard Self.isLikelyTV(candidate) else { continue }
                tvCandidates.append(BotDiscoveredCandidateDevice(
                    id: "tv:\(candidate.host):\(candidate.port)",
                    name: candidate.displayName,
                    category: "tv",
                    transport: "adb",
                    address: candidate.host,
                    port: Int(candidate.port),
                    connectable: true
                ))
            }
        }
        #endif

        // Give BLE / LAN a bounded live collection window if TV didn't already consume it.
        if (startedBLE || startedLAN) && !categories.contains(.tv) {
            try? await Task.sleep(for: .milliseconds(min(budgetMs, 2_500)))
        } else if (startedBLE || startedLAN) && tvCandidates.isEmpty {
            try? await Task.sleep(for: .milliseconds(min(budgetMs / 3, 1_000)))
        }

        var bleCandidates: [BotDiscoveredCandidateDevice] = []
        if categories.contains(.ble) {
            // Strict supported-protocol-only filter: never include generic nearby
            // BLE peripherals (headphones, watches, unknown beacons). The display
            // partition keeps the same 「发现」 visibility rule as 蓝牙设备, so a
            // peripheral hidden there can never surface as a connectable candidate.
            for device in bleStore.devices
            where device.state == "未连接" && BluetoothDevicesPage.isVisible(device) {
                let category: String? = TonoLinkPhoneControlSection.applies(to: device.name)
                    ? "board"
                    : BotDeviceConnectCardBuilder.supportedBLECategory(
                        name: device.name,
                        linkDeviceID: device.linkDeviceID,
                        linkToolCount: device.linkTools.count
                    )
                guard let category else { continue }
                bleCandidates.append(BotDiscoveredCandidateDevice(
                    id: "ble:\(device.id.uuidString.lowercased())",
                    name: device.name,
                    category: category,
                    transport: "ble",
                    peripheralId: device.id.uuidString,
                    connectable: true
                ))
            }
            if startedBLE && discoverScanTask == nil {
                bleStore.stopScan()
            }
        }

        var lanCandidates: [BotDiscoveredCandidateDevice] = []
        if categories.contains(.lan) {
            for candidate in lanDiscovery.candidates {
                let host = candidate.url.host ?? candidate.name
                let port = candidate.url.port ?? 443
                let classified = BotDeviceConnectCardBuilder.classifyLANCandidate(
                    name: candidate.name,
                    host: host
                )
                lanCandidates.append(BotDiscoveredCandidateDevice(
                    id: "lan:\(candidate.id.lowercased())",
                    name: candidate.name,
                    category: classified.category,
                    transport: classified.transport,
                    address: host,
                    port: port,
                    connectable: true
                ))
            }
            if startedLAN && discoverScanTask == nil {
                lanDiscovery.stop()
            }
        }

        let connected = collectConnectedDevices(liveOnlineTVEndpoints: liveOnlineTVEndpoints)
        return BotDeviceDiscoverySnapshot(
            connected: connected,
            candidates: tvCandidates + bleCandidates + lanCandidates,
            troubleshooting: nil,
            title: BotDeviceConnectCardBuilder.defaultTitle
        )
    }

    /// Collects all bound Device Bots with their live online status (1 hardware <-> 1 Bot).
    func collectConnectedDevices(
        liveOnlineTVEndpoints: Set<String> = []
    ) -> [BotDiscoveredConnectedDevice] {
        let registry = DeviceBotRegistry.shared
        let roster = BotProductionHub.shared.roster
        let bleStore = BLEDeviceStore.shared
        var result: [BotDiscoveredConnectedDevice] = []
        var seenBotIDs = Set<String>()

        func botDisplayName(for botID: String, fallback: String) -> String {
            if let name = roster?.profile(for: botID)?.name.trimmingCharacters(in: .whitespacesAndNewlines),
               !name.isEmpty {
                return name
            }
            return fallback
        }

        // 1. Android TV Bots (1:1 per TV — never collapsed)
        #if canImport(PhoneDSHADB)
        let savedADB = ADBSettings.shared.load()
        let savedEndpoint = savedADB.enabled && !savedADB.host.isEmpty
            ? "\(savedADB.host):\(savedADB.port)".lowercased() : nil
        for botID in registry.allAndroidTVBotIDs() where seenBotIDs.insert(botID).inserted {
            let endpointTuple = registry.androidTVEndpoint(forBot: botID)
            let endpoint = endpointTuple.map { "\($0.host):\($0.port)" }
            let key = registry.androidTVKey(forBot: botID) ?? "adb:tv:\(botID)"
            let online: Bool = {
                guard let ep = endpoint?.lowercased() else { return false }
                return liveOnlineTVEndpoints.contains(ep) || savedEndpoint == ep
            }()
            result.append(BotDiscoveredConnectedDevice(
                id: key,
                name: botDisplayName(for: botID, fallback: endpoint ?? NativeText("Android 电视", "Android TV")),
                category: "tv",
                transport: "adb",
                botId: botID,
                online: online,
                endpoint: endpoint
            ))
        }
        #endif

        // 2. TonoLink / XiaoZhi Link Boards
        let activeBoards = Set(registry.connectedBoardNames.map { $0.lowercased() })
        let activeVoice = TonoLinkVoiceHost.shared.activeBoardName?.lowercased()
        for botID in registry.allTonoLinkBotIDs() where seenBotIDs.insert(botID).inserted {
            let boardName = registry.boardName(forBot: botID)
            let linkedDevice = registry.device(forBot: botID)
            let key = registry.deviceID(forBot: botID) ?? "tonolink:\(botID)"
            let online = linkedDevice?.state == "已连接"
                || (boardName.map { activeBoards.contains($0.lowercased()) || activeVoice == $0.lowercased() } ?? false)
            result.append(BotDiscoveredConnectedDevice(
                id: key,
                name: botDisplayName(for: botID, fallback: boardName ?? NativeText("小智 Link", "XiaoZhi Link")),
                category: "board",
                transport: "ble",
                botId: botID,
                online: online,
                endpoint: nil
            ))
        }

        // 3. Metalio E-Ink Bots
        let metalioModel = MetalioTransferModel.shared
        let allMetalioBots = registry.allMetalioBotIDs()
        for botID in allMetalioBots where seenBotIDs.insert(botID).inserted {
            let key = registry.metalioKey(forBot: botID) ?? "metalio:\(botID)"
            let devID = registry.metalioDeviceID(forBot: botID)
            let online = metalioModel.isDeviceOnline(deviceID: devID, totalMetalioBots: allMetalioBots.count)
            let activeHost = metalioModel.activeHost?.trimmingCharacters(in: .whitespacesAndNewlines)
            result.append(BotDiscoveredConnectedDevice(
                id: key,
                name: botDisplayName(for: botID, fallback: NativeText("Metalio 墨水屏", "Metalio E-Ink")),
                category: "metalio",
                transport: "open_device",
                botId: botID,
                online: online,
                endpoint: online ? activeHost : nil
            ))
        }

        // 4. Other connected BLE GATT / Link Bots
        for device in bleStore.devices where device.state == "已连接" {
            let linkKey = DeviceBotKey.link(deviceID: device.linkDeviceID)
            let gattKey = DeviceBotKey.gatt(peripheralUUID: device.id.uuidString)
            let botID = linkKey.flatMap { registry.botID(forDevice: $0) }
                ?? gattKey.flatMap { registry.botID(forDevice: $0) }
            guard let botID, seenBotIDs.insert(botID).inserted else { continue }
            result.append(BotDiscoveredConnectedDevice(
                id: linkKey ?? gattKey ?? "ble:\(device.id.uuidString.lowercased())",
                name: botDisplayName(for: botID, fallback: device.name),
                category: "ble",
                transport: "ble",
                botId: botID,
                online: true,
                endpoint: nil
            ))
        }

        return result
    }

    /// Runs native pairing + `DeviceBotRegistry.ensure*Bot()` for one candidate tapped on
    /// either the `device_connect` card or `发现 → 设备`. Candidates requiring QR/credential
    /// pairing route into their dedicated connection page via `onOpenConnectPage`.
    func connect(
        candidate: BotDiscoveredCandidateDevice,
        onOpenConnectPage: ((BotDeviceConnectRoute) -> Void)? = nil
    ) {
        let route = BotDeviceConnectCardBuilder.connectRoute(
            category: candidate.category,
            transport: candidate.transport,
            name: candidate.name,
            address: candidate.address
        )
        switch route {
        case .openMetalioQR:
            if let enrolledURL = MetalioTransferModel.shared.enrolledURL(
                forCandidateHost: candidate.address,
                port: candidate.port
            ) {
                if connectStates[candidate.id]?.isBusy == true { return }
                connectTasks[candidate.id]?.cancel()
                connectStates[candidate.id] = .connecting(NativeText("正在重连…", "Reconnecting…"))
                connectTasks[candidate.id] = Task { @MainActor [weak self] in
                    guard let self else { return }
                    await self.connectEnrolledMetalioCandidate(
                        candidate,
                        enrolledURL: enrolledURL,
                        onNeedsPairing: { onOpenConnectPage?(.openMetalioQR) }
                    )
                    self.refreshConnectedDevices()
                    self.connectTasks.removeValue(forKey: candidate.id)
                }
                return
            }
            connectStates[candidate.id] = .idle
            onOpenConnectPage?(route)
            return
        case .openLANMCPConnect:
            connectStates[candidate.id] = .idle
            onOpenConnectPage?(route)
            return
        case .directADB, .directBLE:
            break
        }

        if connectStates[candidate.id]?.isBusy == true { return }
        connectTasks[candidate.id]?.cancel()
        connectStates[candidate.id] = .connecting(NativeText("连接中…", "Connecting…"))

        connectTasks[candidate.id] = Task { @MainActor [weak self] in
            guard let self else { return }
            switch route {
            case .directADB:
                await self.connectTVCandidate(candidate)
            case .directBLE:
                await self.connectBLECandidate(candidate)
            case .openMetalioQR, .openLANMCPConnect:
                break
            }
            self.refreshConnectedDevices()
            self.connectTasks.removeValue(forKey: candidate.id)
        }
    }

    private func connectEnrolledMetalioCandidate(
        _ candidate: BotDiscoveredCandidateDevice,
        enrolledURL: String,
        onNeedsPairing: () -> Void
    ) async {
        do {
            let snap = try await MetalioTransferModel.shared.connectEnrolledOpenDevice(urlString: enrolledURL)
            let label = MetalioTransferModel.shared.openDeviceMeta?.title
            let deviceID = MetalioTransferModel.shared.openDeviceMeta?.deviceId
            let botID = await DeviceBotRegistry.shared.ensureMetalioBot(
                host: snap.host,
                deviceID: deviceID,
                label: label
            )
            connectStates[candidate.id] = .connected(botID: botID)
            nearbyCandidates.removeAll { $0.id == candidate.id }
        } catch is CancellationError {
            connectStates[candidate.id] = .idle
        } catch let err as MetalioTransferError {
            if err.kind == .unauthorized || err.kind == .tlsPinMismatch {
                connectStates[candidate.id] = .idle
                onNeedsPairing()
            } else {
                connectStates[candidate.id] = .failed(err.message)
            }
        } catch {
            connectStates[candidate.id] = .failed(error.localizedDescription)
        }
    }

    private func connectTVCandidate(_ candidate: BotDiscoveredCandidateDevice) async {
        #if canImport(PhoneDSHADB)
        guard let host = candidate.address?.trimmingCharacters(in: .whitespacesAndNewlines),
              !host.isEmpty else {
            connectStates[candidate.id] = .failed(NativeText("缺少设备地址", "Missing device address"))
            return
        }
        let port = UInt16(clamping: candidate.port ?? 5555)
        let stream = TVConnector().connect(host: host, port: port)
        var connectedModel: String?
        var failureMessage: String?
        for await phase in stream {
            if Task.isCancelled { return }
            switch phase {
            case .idle, .probing:
                connectStates[candidate.id] = .connecting(NativeText("正在连接…", "Connecting…"))
            case .awaitingAuthorization:
                // Say "device", not "TV": the scan can offer any Android with
                // network ADB (a phone, a box), and the prompt is on THAT screen.
                connectStates[candidate.id] = .connecting(NativeText(
                    "请在设备屏幕上点「允许」…", "Tap Allow on the device's screen…"))
            case .connected(let model):
                connectedModel = model
            case .failed(_, let message):
                failureMessage = message
            }
        }
        if let failureMessage {
            connectStates[candidate.id] = .failed(failureMessage)
            return
        }
        guard let connectedModel else {
            connectStates[candidate.id] = .failed(NativeText("连接已取消", "Connection cancelled"))
            return
        }
        do {
            try await ADBMCPServer.shared.configure(ADBConfiguration(enabled: true, host: host, port: port))
            let deviceID = DeviceBotRegistry.shared.androidTVDeviceID(host: host, port: port)
            let label = connectedModel.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
                ? candidate.name : connectedModel
            let botID = await DeviceBotRegistry.shared.ensureAndroidTVBot(deviceID: deviceID, label: label)
            connectStates[candidate.id] = .connected(botID: botID)
            nearbyCandidates.removeAll { $0.id == candidate.id }
        } catch {
            connectStates[candidate.id] = .failed(error.localizedDescription)
        }
        #else
        connectStates[candidate.id] = .failed(NativeText("当前构建不支持 ADB", "ADB not available"))
        #endif
    }

    private func connectBLECandidate(_ candidate: BotDiscoveredCandidateDevice) async {
        guard let rawUUID = candidate.peripheralId, let uuid = UUID(uuidString: rawUUID) else {
            connectStates[candidate.id] = .failed(NativeText("无效蓝牙标识", "Invalid BLE identifier"))
            return
        }
        let bleStore = BLEDeviceStore.shared
        bleStore.connect(uuid)
        let deadline = ContinuousClock.now + .seconds(8)
        while ContinuousClock.now < deadline {
            if Task.isCancelled { return }
            if let device = bleStore.devices.first(where: { $0.id == uuid }) {
                if device.state == "已连接" {
                    let botID: String?
                    if TonoLinkPhoneControlSection.applies(to: device.name) {
                        botID = await DeviceBotRegistry.shared.ensureBoardBot(name: device.name)
                    } else {
                        if let linkKey = DeviceBotKey.link(deviceID: device.linkDeviceID),
                           let existing = DeviceBotRegistry.shared.botID(forDevice: linkKey) {
                            botID = existing
                        } else {
                            DeviceBotRegistry.shared.gattGrantTurnedOn(
                                peripheralUUID: device.id.uuidString,
                                name: device.name,
                                profiles: device.profiles.map(\.rawValue)
                            )
                            try? await Task.sleep(for: .milliseconds(350))
                            botID = DeviceBotKey.gatt(peripheralUUID: device.id.uuidString)
                                .flatMap { DeviceBotRegistry.shared.botID(forDevice: $0) }
                        }
                    }
                    connectStates[candidate.id] = .connected(botID: botID)
                    nearbyCandidates.removeAll { $0.id == candidate.id }
                    return
                }
            }
            try? await Task.sleep(for: .milliseconds(250))
        }
        connectStates[candidate.id] = .failed(NativeText("蓝牙连接超时，请重试", "Bluetooth connection timed out"))
    }

    #if canImport(PhoneDSHADB)
    private static func rememberedTVCandidates() -> [TVCandidate] {
        TVDeviceDirectory.shared.records().map { record in
            let model = record.model.trimmingCharacters(in: .whitespacesAndNewlines)
            return TVCandidate(
                id: "\(record.host):\(record.port)",
                host: record.host,
                port: record.port,
                displayName: model.isEmpty ? "Android TV · \(record.host)" : model,
                kind: .androidTV,
                evidence: [.remembered(record.serial)],
                score: 70,
                authorization: .granted
            )
        }
    }

    /// ADB is not always on 5555: the candidate's own port (from `_adb._tcp`
    /// Bonjour or the port it was last connected on) counts, as do the two
    /// common defaults the scan dials.
    /// The name shown for a discovered Android device. Wireless-debugging
    /// Bonjour names (`adb-<serial>`) mean nothing to a person.
    nonisolated static func friendlyAndroidName(_ raw: String) -> String {
        let name = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if name.isEmpty || name.lowercased().hasPrefix("adb-") {
            return NativeText("Android 设备", "Android device")
        }
        return name
    }

    nonisolated static func hasADBPortEvidence(_ candidate: TVCandidate) -> Bool {
        candidate.evidence.contains { evidence in
            if case .port(let p) = evidence { return p == candidate.port || p == 5555 || p == 4555 }
            return false
        }
    }

    private static func isLikelyTV(_ candidate: TVCandidate) -> Bool {
        let hasADBPort = hasADBPortEvidence(candidate)
        let hasADBBonjour = candidate.evidence.contains { evidence in
            if case .bonjour(let service) = evidence {
                let lower = service.lowercased()
                return lower.contains("_adb._tcp") || lower.contains("_androidtvremote2._tcp")
            }
            return false
        }
        let isAuthorizedOrRemembered = candidate.authorization == .granted
            || candidate.authorization == .required
            || candidate.evidence.contains { evidence in
                if case .remembered = evidence { return true }
                return false
            }
        return BotDeviceConnectCardBuilder.isSupportedADBTV(
            kind: candidate.kind.rawValue,
            hasADBPort: hasADBPort,
            hasADBBonjour: hasADBBonjour,
            isAuthorizedOrRemembered: isAuthorizedOrRemembered
        )
    }
    #endif
}

/// Bridges `BotDeviceDiscoveryHost` (PhoneDSHBot) to `DeviceDiscoveryCoordinator`.
struct ProbeDeviceDiscoveryHost: BotDeviceDiscoveryHost {
    func discover(request: BotDeviceDiscoveryRequest) async throws -> BotDeviceDiscoverySnapshot {
        await MainActor.run {
            DeviceDiscoveryCoordinator.shared.refreshConnectedDevices()
        }
        return await DeviceDiscoveryCoordinator.shared.performLiveScan(request: request)
    }
}
#endif
