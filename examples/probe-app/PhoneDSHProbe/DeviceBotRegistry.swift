// SPDX-License-Identifier: MIT
// One Bot per connected device (spec/device/v1/device-bot.md, device-bot-v1). The key space, the
// name and description templates and the idempotent creation decision live in
// Sources/PhoneDSHBot/DeviceBot and run the shared golden file; this file only decides *when* a
// trigger fires and adapts the Bot host. The binding is phone-local (the shared Bot profile is
// unchanged): a deleted Bot is created again at the next trigger; forgetting the device keeps
// its Bot; a Bot is never found by its name or description.
//
// Triggers wired here (device-bot.md §4):
//   - Link device: identity passed and `tools/list` returned (observed on the device store).
//   - TonoLink board voice link: legacy key `tonolink:<name>` until the board lists tools, then
//     the Link key takes over and the legacy binding moves to it (alias).
//   - Standard GATT device (BUG-IOS-315): connected non-Link/non-board peripheral (auto-trusted
//     when `BLEDeviceStore.trustConnectedDevices = true` or explicitly granted via
//     `BluetoothDevicesPage`) creates/reuses `gatt:<uuid>` idempotently through `DeviceBotBinder`.
//   - LAN MCP: triggered via `lanGrantSaved(host:port:name:)` when the user saves an exact-URL
//     grant and credential.
import Foundation
import PhoneDSHBLE
import PhoneDSHBot

@MainActor
final class DeviceBotRegistry {
    static let shared = DeviceBotRegistry()

    private let store: DeviceBotMapStore
    private let binder: DeviceBotBinder
    private var watcher: Task<Void, Never>?
    private var lastFailure: [String: String] = [:]
    /// Per-connection edge gate: each connected device triggers automatic Bot creation
    /// at most once per live connection so deleting a Bot never resurrects 3 seconds later.
    private var connectionGate = DeviceBotConnectionGate()

    init(defaults: UserDefaults = .standard) {
        let store = DeviceBotMapStore(defaults: defaults)
        self.store = store
        self.binder = DeviceBotBinder(store: store, host: ProbeDeviceBotHost())
    }

    // MARK: Lookups

    func botID(forDevice deviceID: String) -> String? { store.bindings[deviceID.lowercased()] }

    /// Every key bound to this Bot (a board holds its legacy key and its Link key).
    private func keys(forBot botID: String) -> [String] {
        store.bindings.filter { $0.value == botID }.map(\.key).sorted()
    }

    /// The device a Bot manages, if any: its Link key when it has one, else its first key.
    func deviceID(forBot botID: String) -> String? {
        let keys = keys(forBot: botID)
        return keys.first { !$0.contains(":") } ?? keys.first
    }

    /// The device record a Bot manages, when it is known to the device store.
    func device(forBot botID: String) -> BLEDeviceStore.Device? {
        for key in keys(forBot: botID) where !key.contains(":") {
            if let device = BLEDeviceStore.shared.devices.first(where: { $0.linkDeviceID.lowercased() == key })
                ?? BLEDeviceStore.shared.devices.first(where: { $0.linkIdentity == key }) {
                return device
            }
        }
        return nil
    }

    /// The TonoLink board's voice link connects outside the Link device list.
    private(set) var boardName: String?

    func boardConnected(name: String) {
        if let previous = boardName, previous != name,
           let oldKey = DeviceBotKey.tonolink(bleName: previous) {
            connectionGate.markDisconnected(oldKey)
        }
        boardName = name
        if let key = DeviceBotKey.tonolink(bleName: name) {
            connectionGate.markDisconnected(key)
        }
        trace("board connected \(name) runtime=\(ChatModel.shared.botRuntime != nil)")
        Task { await ensureBoard(name: name) }
    }

    func boardDisconnected() {
        guard let name = boardName else { return }
        if let key = DeviceBotKey.tonolink(bleName: name) {
            connectionGate.markDisconnected(key)
        }
        if let linkKey = boardLinkKey(name: name) {
            connectionGate.markDisconnected(linkKey)
        }
        boardName = nil
        trace("board disconnected \(name)")
    }

    /// The Bot of the TonoLink board the voice link last connected to, if there is one.
    func tonoLinkBotID() -> String? {
        guard let name = boardName else { return nil }
        if let linkKey = boardLinkKey(name: name), let bot = store.bindings[linkKey] { return bot }
        return DeviceBotKey.tonolink(bleName: name).flatMap { store.bindings[$0] }
    }

    /// Resolves a TonoLink board's BLE name from its bound keys (legacy `tonolink:` key first,
    /// falling back to the Link-bound device's BLE name when it matches `isTonoLinkBoard`).
    /// Never infers identity from Bot display name or description (device-bot.md §6).
    nonisolated static func resolveBoardName(
        keys: [String],
        linkedDeviceName: String?,
        isTonoLinkBoard: (String) -> Bool
    ) -> String? {
        if let legacy = keys.lazy.compactMap(DeviceBotKey.tonolinkName(inKey:)).first {
            return legacy
        }
        if let linkedDeviceName, !linkedDeviceName.isEmpty, isTonoLinkBoard(linkedDeviceName) {
            return linkedDeviceName
        }
        return nil
    }

    /// The board's BLE name when this Bot is a TonoLink board's (legacy voice key or Link-only).
    func boardName(forBot botID: String) -> String? {
        Self.resolveBoardName(
            keys: keys(forBot: botID),
            linkedDeviceName: device(forBot: botID)?.name,
            isTonoLinkBoard: TonoLinkPhoneControlSection.applies(to:)
        )
    }

    private func trace(_ line: String) { TonoLinkVoiceHost.shared.log("device-bot " + line) }

    // MARK: Triggers

    /// Watches the device list while the app runs; creates a Bot for each Link device without one.
    func start() {
        guard watcher == nil else { return }
        trace("watcher started")
        watcher = Task { [weak self] in
            while !Task.isCancelled {
                await self?.createMissingBots()
                try? await Task.sleep(for: .seconds(3))
            }
        }
    }

    private func createMissingBots() async {
        // Reconcile disconnect state even before the Bot runtime is ready so a
        // dropped board never stays latched across polls.
        if !TonoLinkVoiceHost.shared.isArmed {
            boardDisconnected()
        }

        let deviceStore = BLEDeviceStore.shared
        var activeKeys = Set<String>()
        var linkCandidates: [BLEDeviceStore.Device] = []
        var gattCandidates: [GattBotTrigger] = []

        if TonoLinkVoiceHost.shared.isArmed, let board = boardName {
            if let key = DeviceBotKey.tonolink(bleName: board) {
                activeKeys.insert(key)
            }
            if let linkKey = connectedBoardLinkKey(name: board) {
                activeKeys.insert(linkKey)
            }
        }

        for device in deviceStore.devices where device.state == "已连接" {
            if !device.linkDeviceID.isEmpty && !device.linkTools.isEmpty {
                if let key = DeviceBotKey.link(deviceID: device.linkDeviceID) {
                    activeKeys.insert(key)
                    if TonoLinkPhoneControlSection.applies(to: device.name),
                       let alias = DeviceBotKey.tonolink(bleName: device.name) {
                        activeKeys.insert(alias)
                    }
                    linkCandidates.append(device)
                }
                continue
            }
            let isBoard = TonoLinkPhoneControlSection.applies(to: device.name)
            if let trigger = GattBotTrigger.connectedTrigger(
                for: device,
                trustConnectedDevices: deviceStore.trustConnectedDevices,
                isBoard: isBoard
            ), let key = DeviceBotKey.gatt(peripheralUUID: trigger.peripheralUUID) {
                activeKeys.insert(key)
                gattCandidates.append(trigger)
            }
        }

        connectionGate.pruneDisconnected(keeping: activeKeys)

        guard ChatModel.shared.botRuntime != nil else { return }
        if TonoLinkVoiceHost.shared.isArmed, let board = boardName {
            await ensureBoard(name: board)
        }
        for device in linkCandidates {
            await ensureLink(device)
        }
        for trigger in gattCandidates {
            await ensureGatt(trigger)
        }
    }

    private func ensureGatt(_ trigger: GattBotTrigger) async {
        guard let key = DeviceBotKey.gatt(peripheralUUID: trigger.peripheralUUID) else { return }
        await run(DeviceBotRequest(key: key, rawName: trigger.name,
                                   description: DeviceBotText.gattDescription(profiles: trigger.profiles)),
                  trackConnection: true)
    }

    /// Voice link: the Link key when the board already has one (the legacy key is never created
    /// for such a board), otherwise the legacy key.
    private func ensureBoard(name: String) async {
        guard TonoLinkVoiceHost.shared.isArmed else { return }
        if let device = BLEDeviceStore.shared.devices.first(where: {
            $0.state == "已连接" && $0.name == name && !$0.linkDeviceID.isEmpty && !$0.linkTools.isEmpty
        }) {
            await ensureLink(device)
            return
        }
        guard let key = DeviceBotKey.tonolink(bleName: name) else { return }
        await run(DeviceBotRequest(key: key, rawName: DeviceBotText.boardName,
                                   description: DeviceBotText.boardDescription),
                  trackConnection: true)
    }

    // MARK: Explicit-grant triggers (device-bot.md §4). Entry points only; call sites are the
    // user's grant actions in the BLE device page and the MCP settings save path.

    /// Standard GATT: the user turned on a read or alert grant for this peripheral.
    func gattGrantTurnedOn(peripheralUUID: String, name: String, profiles: [String]) {
        guard let key = DeviceBotKey.gatt(peripheralUUID: peripheralUUID) else { return }
        Task { await run(DeviceBotRequest(key: key, rawName: name,
                                          description: DeviceBotText.gattDescription(profiles: profiles))) }
    }

    /// LAN MCP: the user saved the exact-URL grant and the credential for this endpoint.
    func lanGrantSaved(host: String, port: Int, name: String) {
        guard let key = DeviceBotKey.lan(host: host, port: port) else { return }
        Task { await run(DeviceBotRequest(key: key, rawName: name,
                                          description: DeviceBotText.lanDescription(host: host))) }
    }

    // MARK: Xiaozhi (xiaozhi-firmware.md §4). DEBUG only; the trigger is the user's tap on
    // 「信任并创建 Bot」 in the 小智固件 page, never a bare OTA check.

    /// The Bot bound to this xiaozhi board's MAC, if any.
    func xiaozhiBotID(mac: String) -> String? {
        XiaozhiBotSDK.key(mac: mac).flatMap { store.bindings[$0] }
    }

    /// The MAC of the xiaozhi board this Bot manages, if it is a xiaozhi device Bot.
    func xiaozhiMAC(forBot botID: String) -> String? {
        keys(forBot: botID).lazy.compactMap { XiaozhiBotSDK.mac(inKey: $0) }.first
    }

    /// The user trusted this recorded device: create (or find) its Bot. Returns the Bot id, nil when the
    /// key is invalid or the Bot runtime is not ready. Idempotent (`DeviceBotBinder.ensure`).
    @discardableResult
    func xiaozhiTrusted(mac: String) async -> String? {
        guard let request = XiaozhiBotSDK.request(mac: mac) else { return nil }
        await run(request)
        return store.bindings[request.key]
    }

    private func ensureLink(_ device: BLEDeviceStore.Device) async {
        guard device.state == "已连接" else { return }
        guard let key = DeviceBotKey.link(deviceID: device.linkDeviceID) else { return }
        let isBoard = TonoLinkPhoneControlSection.applies(to: device.name)
        let request = isBoard
            ? DeviceBotRequest(key: key, rawName: DeviceBotText.boardName, description: DeviceBotText.boardDescription,
                               alias: DeviceBotKey.tonolink(bleName: device.name))
            : DeviceBotRequest(key: key, rawName: device.name,
                               description: DeviceBotText.linkDescription(tools: device.linkTools))
        await run(request, trackConnection: true)
    }

    private func boardLinkKey(name: String) -> String? {
        BLEDeviceStore.shared.devices.first { $0.name == name && !$0.linkDeviceID.isEmpty && !$0.linkTools.isEmpty }
            .flatMap { DeviceBotKey.link(deviceID: $0.linkDeviceID) }
    }

    private func connectedBoardLinkKey(name: String) -> String? {
        BLEDeviceStore.shared.devices.first {
            $0.state == "已连接" && $0.name == name && !$0.linkDeviceID.isEmpty && !$0.linkTools.isEmpty
        }.flatMap { DeviceBotKey.link(deviceID: $0.linkDeviceID) }
    }

    private func run(_ request: DeviceBotRequest, trackConnection: Bool = false) async {
        if trackConnection, !connectionGate.shouldHandle(request.key) { return }
        let outcome = await binder.ensure(request)
        if trackConnection || request.key.hasPrefix("gatt:") {
            connectionGate.recordHandled(key: request.key, alias: request.alias, outcome: outcome)
        }
        switch outcome {
        case .existing, .busy, .backingOff: break
        case .bound(let bot): trace("\(request.key): bound \(bot)")
        case .created(let bot): trace("\(request.key): created \(bot)")
        case .failed(let reason):
            // One line per distinct failure, not one per 3 s poll (the "gave up" line repeats).
            if lastFailure[request.key] != reason { lastFailure[request.key] = reason; trace("\(request.key): \(reason)") }
        }
    }
}

/// The Bot host of the probe app: roster from the roster model, creation rows from the durable
/// event log, creation through the production composition.
@MainActor
private final class ProbeDeviceBotHost: DeviceBotHost {
    private var composition: BotRuntimeComposition? { ChatModel.shared.botRuntime }

    private struct NoRuntime: Error {}

    func roster() async throws -> [(id: String, name: String)] {
        guard let composition else { throw NoRuntime() }
        return composition.rosterModel.bots.map { ($0.id, $0.name) }
    }

    func createdBots() async throws -> [String: String] {
        guard let composition else { throw NoRuntime() }
        var created: [String: String] = [:]
        for event in try await BotProductionEventReader.all(domain: composition.domain)
        where event.type == "ui.system_event" && event.data["event"]?.stringValue == "teammate.created" {
            if let creationID = event.data["author"]?["creationId"]?.stringValue,
               let bot = event.data["agentId"]?.stringValue {
                created[creationID] = bot
            }
        }
        return created
    }

    func createDeviceBot(name: String, description: String, key: String, creationID: String) async throws -> String {
        guard let composition else { throw NoRuntime() }
        // device-bot.md §6: the Bot and its `teammate.created` row exist together or not at all.
        return try await DeviceBotCreation.createAtomically(
            create: {
                try await composition.createBot(
                    name: name, description: description, color: nil, hairstyle: nil, author: nil).id
            },
            audit: { botID in try await Self.appendCreatedRow(composition: composition, botID: botID, key: key, creationID: creationID) },
            discard: { botID in try? await composition.deleteBot(botID) })
    }

    private static func appendCreatedRow(composition: BotRuntimeComposition, botID: String, key: String, creationID: String) async throws {
        let profile = try await composition.profileStore.roster().bots.first { $0.id == botID }
        guard let profile else { throw NoRuntime() }
        // CCR (device-bot-v1 §6): `BotTeammateAuthor` has no device kind, key or creation id, and
        // the audit event is encoded in BotRuntimeComposition. Until the contract owner extends
        // that path, the registry appends the same `teammate.created` row itself, with the author
        // `{kind:"device", key, creationId}`, right after the Bot exists. A kill between the two
        // calls is the documented "intent without a created event" case (device-bot.md §6).
        let eventID = "teammate-created-\(profile.id)"
        let event = BotEvent(
            type: "ui.system_event", eventId: eventID,
            time: botProductionNowMilliseconds(), origin: .local(source: "comm-service"),
            traceId: eventID,
            principal: BotPrincipal(botId: profile.id, sessionId: nil, kind: "team"),
            causationId: nil, correlationId: creationID,
            data: .object([
                "event": .string("teammate.created"),
                "agentId": .string(profile.id),
                "name": .string(profile.name),
                "description": .string(profile.description),
                "author": .object([
                    "kind": .string("device"),
                    "key": .string(key),
                    "creationId": .string(creationID),
                ]),
            ]))
        _ = try await composition.domain.append(event)
    }
}

/// The xiaozhi device-Bot key, name and description come from the SDK (`DeviceBotKey.xiaozhi(mac:)`,
/// `DeviceBotText.xiaozhiRawName` / `xiaozhiDescription`, Sources/PhoneDSHBot/DeviceBot, spec
/// xiaozhi-firmware.md §4) so this app never writes that text itself.
private enum XiaozhiBotSDK {
    static let keyPrefix = "xiaozhi:"

    static func key(mac: String) -> String? { DeviceBotKey.xiaozhi(mac: mac) }

    /// The MAC inside a `xiaozhi:<mac>` key (spec §4 key grammar), nil for any other key.
    static func mac(inKey key: String) -> String? {
        guard key.hasPrefix(keyPrefix) else { return nil }
        let mac = String(key.dropFirst(keyPrefix.count))
        return mac.isEmpty ? nil : mac
    }

    static func request(mac: String) -> DeviceBotRequest? {
        guard let key = DeviceBotKey.xiaozhi(mac: mac),
              let rawName = DeviceBotText.xiaozhiRawName(mac: mac),
              let description = DeviceBotText.xiaozhiDescription(mac: mac) else { return nil }
        return DeviceBotRequest(key: key, rawName: rawName, description: description)
    }
}
