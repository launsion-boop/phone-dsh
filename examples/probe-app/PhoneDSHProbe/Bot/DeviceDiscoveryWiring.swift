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
            let hasADBPort = candidate.evidence.contains(.port(5555))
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
