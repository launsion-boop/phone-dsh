// SPDX-License-Identifier: MIT

import Foundation
import PhoneDSHBot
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
/// Runs real live discovery across requested categories (`tv`, `ble`, `lan`), merges with
/// already-bound device Bots, and never auto-pairs or creates a Bot.
final class DeviceDiscoveryWiring: BotDeviceDiscoveryHost, @unchecked Sendable {
    private let profileStore: BotProfileStore

    init(profileStore: BotProfileStore) {
        self.profileStore = profileStore
    }

    func discover(request: BotDeviceDiscoveryRequest) async throws -> BotDeviceDiscoverySnapshot {
        let categories = Set(request.categories)
        let budgetMs = max(1_000, min(request.timeoutMilliseconds, 10_000))

        async let connectedTask = collectConnectedDevices()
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

    private func collectConnectedDevices() async -> [BotDiscoveredConnectedDevice] {
        let roster = (try? await profileStore.roster())?.bots ?? []
        guard !roster.isEmpty else { return [] }
        #if canImport(PhoneDSHBLE) && canImport(UIKit)
        return await MainActor.run {
            let registry = DeviceBotRegistry.shared
            var items: [BotDiscoveredConnectedDevice] = []
            for bot in roster {
                guard let key = registry.deviceID(forBot: bot.id), !key.isEmpty else { continue }
                let lowerKey = key.lowercased()
                let bleDevice = registry.device(forBot: bot.id)
                let (category, transport): (String, String)
                if lowerKey.hasPrefix("adb:") || lowerKey.hasPrefix("tv:") {
                    category = "tv"
                    transport = "adb"
                } else if lowerKey.hasPrefix("tonolink:") {
                    category = "board"
                    transport = "ble"
                } else if lowerKey.hasPrefix("metalio:") {
                    category = "metalio"
                    transport = "open_device"
                } else if lowerKey.hasPrefix("lan:") {
                    category = "lan"
                    transport = "lan_mcp"
                } else {
                    category = "ble"
                    transport = "ble"
                }
                let online = bleDevice?.state == "已连接"
                items.append(
                    BotDiscoveredConnectedDevice(
                        id: key,
                        name: bot.name,
                        category: category,
                        transport: transport,
                        botId: bot.id,
                        online: online
                    )
                )
            }
            return items
        }
        #else
        return []
        #endif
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
            return snapshot.compactMap { dev in
                guard let category = BotDeviceConnectCardBuilder.supportedBLECategory(
                    name: dev.name,
                    linkDeviceID: dev.linkDeviceID,
                    linkToolCount: dev.linkTools.count
                ) else { return nil }
                return BotDiscoveredCandidateDevice(
                    id: "ble:\(dev.id.uuidString)",
                    name: dev.name,
                    category: category,
                    transport: "ble",
                    peripheralId: dev.id.uuidString,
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
                    connectable: true
                )
            }
        }
        #else
        return []
        #endif
    }
}
