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
//   - Standard GATT device: triggered via `gattGrantTurnedOn(peripheralUUID:name:profiles:)`
//     when the user turns on a read or alert grant in `BluetoothDevicesPage`.
//   - LAN MCP: triggered via `lanGrantSaved(host:port:name:)` when the user saves an exact-URL
//     grant and credential.
import Foundation
#if canImport(PhoneDSHADB)
import PhoneDSHADB
#endif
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

    /// Remembered canonical Metalio host -> stable `device.meta.device_id` map so reconnecting
    /// by hostname or IP never creates a duplicate Bot for the same hardware unit.
    private var metalioHostDeviceIDs: [String: String] = [:]

    init(defaults: UserDefaults = .standard) {
        let store = DeviceBotMapStore(defaults: defaults)
        self.store = store
        self.binder = DeviceBotBinder(store: store, host: ProbeDeviceBotHost())
    }

    // MARK: Lookups

    func botID(forDevice deviceID: String) -> String? { store.bindings[deviceID.lowercased()] }

    /// Every key bound to this Bot (a board holds its legacy key and its Link key).
    func boundKeys(forBot botID: String) -> [String] {
        store.bindings.filter { $0.value == botID }.map(\.key).sorted()
    }

    private func keys(forBot botID: String) -> [String] {
        boundKeys(forBot: botID)
    }

    /// Removes one device key from the binding map and from the pending-creation intents
    /// together, using the store's lowercase key space so `Metalio-ABC` and `metalio-abc`
    /// cannot both survive a forget. The Bot itself is kept (device-bot.md §6), and the
    /// per-connection edge gate is cleared so a later reconnect is a fresh trigger.
    func unbindDeviceKey(_ key: String) {
        let normalized = key.lowercased()
        var nextBindings = store.bindings
        var nextIntents = store.intents
        let removedBinding = nextBindings.removeValue(forKey: normalized) != nil
        let removedIntent = nextIntents.removeValue(forKey: normalized) != nil
        if removedBinding || removedIntent {
            store.write(bindings: nextBindings, intents: nextIntents)
        }
        connectionGate.markDisconnected(normalized)
    }

    /// Deletes one bound hardware unit together with its own dedicated Bot, leaving every
    /// sibling unit (and its Bot) untouched.
    func unbindAndDeleteBot(_ botID: String) async {
        let matchedKeys = keys(forBot: botID)
        if !matchedKeys.isEmpty {
            let matchedSet = Set(matchedKeys)
            let nextBindings = store.bindings.filter { $0.value != botID }
            let nextIntents = store.intents.filter { !matchedSet.contains($0.key) }
            store.write(bindings: nextBindings, intents: nextIntents)
            for key in matchedKeys {
                connectionGate.markDisconnected(key)
            }
        }
        try? await ChatModel.shared.botRuntime?.deleteBot(botID)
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

    /// Active TonoLink boards connected over voice link or BLE Link (1 board <-> 1 Bot).
    private(set) var connectedBoardNames: Set<String> = []
    private(set) var lastActiveBoardName: String?

    /// Compatibility accessor returning the most recently active connected board name.
    var boardName: String? {
        if let last = lastActiveBoardName, connectedBoardNames.contains(last) {
            return last
        }
        return connectedBoardNames.sorted().first
    }

    func boardConnected(name: String) {
        let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }
        connectedBoardNames.insert(trimmed)
        lastActiveBoardName = trimmed
        if let key = DeviceBotKey.tonolink(bleName: trimmed) {
            connectionGate.markDisconnected(key)
        }
        if let linkKey = boardLinkKey(name: trimmed) {
            connectionGate.markDisconnected(linkKey)
        }
        trace("board connected \(trimmed) active_boards=\(connectedBoardNames.count) runtime=\(ChatModel.shared.botRuntime != nil)")
        Task { await ensureBoard(name: trimmed) }
    }

    /// Drops one board (or every board when `name` is nil) without touching sibling boards.
    func boardDisconnected(name: String? = nil) {
        if let name {
            let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !trimmed.isEmpty, connectedBoardNames.remove(trimmed) != nil else { return }
            if let key = DeviceBotKey.tonolink(bleName: trimmed) {
                connectionGate.markDisconnected(key)
            }
            if let linkKey = boardLinkKey(name: trimmed) {
                connectionGate.markDisconnected(linkKey)
            }
            if lastActiveBoardName == trimmed {
                lastActiveBoardName = connectedBoardNames.sorted().first
            }
            trace("board disconnected \(trimmed) remaining=\(connectedBoardNames.count)")
            return
        }
        guard !connectedBoardNames.isEmpty else { return }
        let names = connectedBoardNames
        for board in names {
            if let key = DeviceBotKey.tonolink(bleName: board) {
                connectionGate.markDisconnected(key)
            }
            if let linkKey = boardLinkKey(name: board) {
                connectionGate.markDisconnected(linkKey)
            }
        }
        connectedBoardNames.removeAll()
        lastActiveBoardName = nil
        trace("boards disconnected (\(names.count))")
    }

    /// Resolves the dedicated Bot bound to a specific TonoLink board by BLE name.
    func tonoLinkBotID(forBoardName name: String) -> String? {
        let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return nil }
        if let linkKey = boardLinkKey(name: trimmed), let bot = store.bindings[linkKey] { return bot }
        return DeviceBotKey.tonolink(bleName: trimmed).flatMap { store.bindings[$0] }
    }

    /// The Bot of the active/most-recent TonoLink board, if there is one.
    func tonoLinkBotID() -> String? {
        if let name = boardName, let bot = tonoLinkBotID(forBoardName: name) {
            return bot
        }
        return allTonoLinkBotIDs().first
    }

    /// All distinct XiaoZhi Link / TonoLink Device Bot IDs currently bound on this phone.
    func allTonoLinkBotIDs() -> [String] {
        var seen = Set<String>()
        var result: [String] = []
        for (key, botID) in store.bindings.sorted(by: { $0.key < $1.key }) {
            let matches: Bool
            if DeviceBotKey.tonolinkName(inKey: key) != nil {
                matches = true
            } else if !key.contains(":"),
                      let device = BLEDeviceStore.shared.devices.first(where: {
                          $0.linkDeviceID.lowercased() == key || $0.linkIdentity == key
                      }),
                      TonoLinkPhoneControlSection.applies(to: device.name) {
                matches = true
            } else {
                matches = false
            }
            if matches, seen.insert(botID).inserted {
                result.append(botID)
            }
        }
        return result
    }

    func isTonoLinkBot(_ botID: String) -> Bool {
        boardName(forBot: botID) != nil
    }

    /// Immediately ensures (creates or reuses) the dedicated Bot for a specific XiaoZhi Link board.
    @discardableResult
    func ensureBoardBot(name: String) async -> String? {
        let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return nil }
        connectedBoardNames.insert(trimmed)
        lastActiveBoardName = trimmed
        await ensureBoard(name: trimmed, explicit: true)
        return tonoLinkBotID(forBoardName: trimmed)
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
        let deviceStore = BLEDeviceStore.shared
        let voiceBoard = TonoLinkVoiceHost.shared.activeBoardName
        let connectedBLEBoards = Set(
            deviceStore.devices
                .filter { $0.state == "已连接" && TonoLinkPhoneControlSection.applies(to: $0.name) }
                .map(\.name)
        )
        // Reconcile disconnect state per board so dropping one board never disconnects siblings.
        for board in Array(connectedBoardNames) {
            if board != voiceBoard && !connectedBLEBoards.contains(board) {
                boardDisconnected(name: board)
            }
        }
        if let voiceBoard {
            connectedBoardNames.insert(voiceBoard)
            if lastActiveBoardName == nil { lastActiveBoardName = voiceBoard }
        }
        for bleBoard in connectedBLEBoards {
            connectedBoardNames.insert(bleBoard)
            if lastActiveBoardName == nil { lastActiveBoardName = bleBoard }
        }

        var activeKeys = Set<String>()
        var linkCandidates: [BLEDeviceStore.Device] = []

        for board in connectedBoardNames.sorted() {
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
            }
        }

        connectionGate.pruneDisconnected(keeping: activeKeys)

        guard ChatModel.shared.botRuntime != nil else { return }
        for board in connectedBoardNames.sorted() {
            await ensureBoard(name: board)
        }
        for device in linkCandidates {
            await ensureLink(device)
        }
    }

    /// Voice link: the Link key when the board already has one (the legacy key is never created
    /// for such a board), otherwise the legacy key.
    private func ensureBoard(name: String, explicit: Bool = false) async {
        guard explicit || connectedBoardNames.contains(name) || TonoLinkVoiceHost.shared.isArmed else { return }
        if let device = BLEDeviceStore.shared.devices.first(where: {
            $0.state == "已连接" && $0.name.caseInsensitiveCompare(name) == .orderedSame
                && !$0.linkDeviceID.isEmpty && !$0.linkTools.isEmpty
        }) {
            await ensureLink(device)
            return
        }
        guard let key = DeviceBotKey.tonolink(bleName: name) else { return }
        await run(DeviceBotRequest(key: key, rawName: DeviceBotText.boardName(bleName: name),
                                   description: DeviceBotText.boardDescription),
                  trackConnection: !explicit)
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

    // MARK: Android TV / LAN ADB Device Bot (1 TV <-> 1 Dedicated Bot)

    func androidTVBotID(forDeviceID deviceID: String) -> String? {
        DeviceBotKey.androidTV(deviceID: deviceID).flatMap { store.bindings[$0] }
    }

    func androidTVBotID() -> String? {
        #if canImport(PhoneDSHADB)
        let config = ADBSettings.shared.load()
        if !config.host.isEmpty {
            let derivedID = androidTVDeviceID(host: config.host, port: config.port)
            if let botID = androidTVBotID(forDeviceID: derivedID) {
                return botID
            }
            if let botID = androidTVBotID(forDeviceID: "\(config.host):\(config.port)") {
                return botID
            }
        }
        #endif
        return store.bindings[DeviceBotKey.androidTV] ?? allAndroidTVBotIDs().first
    }

    func allAndroidTVBotIDs() -> [String] {
        var seen = Set<String>()
        var result: [String] = []
        for (key, botID) in store.bindings.sorted(by: { $0.key < $1.key })
        where DeviceBotKey.isAndroidTVKey(key) {
            if seen.insert(botID).inserted {
                result.append(botID)
            }
        }
        return result
    }

    func isAndroidTVBot(_ botID: String) -> Bool {
        keys(forBot: botID).contains(where: DeviceBotKey.isAndroidTVKey)
    }

    func androidTVDeviceID(forBot botID: String) -> String? {
        keys(forBot: botID).lazy.compactMap(DeviceBotKey.androidTVDeviceID(inKey:)).first
    }

    func androidTVKey(forBot botID: String) -> String? {
        let bound = keys(forBot: botID).filter(DeviceBotKey.isAndroidTVKey)
        return bound.first(where: { $0 != DeviceBotKey.androidTV }) ?? bound.first
    }

    #if canImport(PhoneDSHADB)
    /// Derives a stable device identifier for an ADB endpoint: prefers the remembered ADB serial
    /// (which survives DHCP IP changes), falling back to `host:port`.
    func androidTVDeviceID(host: String, port: UInt16) -> String {
        let trimmedHost = host.trimmingCharacters(in: .whitespacesAndNewlines)
        if let record = TVDeviceDirectory.shared.records().first(where: {
            $0.host == trimmedHost && $0.port == port && !$0.serial.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        }) {
            return record.serial
        }
        return "\(trimmedHost):\(port)"
    }

    /// Resolves the specific LAN ADB `(host, port)` bound to `botID`, if known.
    func androidTVEndpoint(forBot botID: String) -> (host: String, port: UInt16)? {
        if let devID = androidTVDeviceID(forBot: botID) {
            let targetKey = DeviceBotKey.androidTVPrefix + devID
            if let record = TVDeviceDirectory.shared.records().first(where: { record in
                DeviceBotKey.androidTV(deviceID: record.serial) == targetKey
                    || DeviceBotKey.androidTV(deviceID: "\(record.host):\(record.port)") == targetKey
            }) {
                return (record.host, record.port)
            }
            if let dash = devID.lastIndex(of: "-") {
                let hostPart = String(devID[..<dash])
                let portPart = String(devID[devID.index(after: dash)...])
                if !hostPart.isEmpty, let portNum = UInt16(portPart), portNum > 0 {
                    return (hostPart, portNum)
                }
            }
        }
        if isAndroidTVBot(botID) {
            let config = ADBSettings.shared.load()
            if !config.host.isEmpty {
                return (config.host, config.port)
            }
        }
        return nil
    }
    #endif

    @discardableResult
    func ensureAndroidTVBot(deviceID: String, label: String? = nil) async -> String? {
        guard let key = DeviceBotKey.androidTV(deviceID: deviceID) else {
            return await ensureAndroidTVBot()
        }
        let alias = DeviceBotBinding.androidTVLegacyAlias(forKey: key, bindings: store.bindings)
        let request = DeviceBotRequest(
            key: key,
            rawName: DeviceBotText.androidTVName(deviceLabel: label),
            description: DeviceBotText.androidTVDescription,
            alias: alias
        )
        await run(request)
        return store.bindings[key]
    }

    @discardableResult
    func ensureAndroidTVBot() async -> String? {
        #if canImport(PhoneDSHADB)
        let config = ADBSettings.shared.load()
        let host = config.host.trimmingCharacters(in: .whitespacesAndNewlines)
        if !host.isEmpty {
            let deviceID = androidTVDeviceID(host: host, port: config.port)
            let model = TVDeviceDirectory.shared.records().first(where: {
                $0.host == host && $0.port == config.port
            })?.model
            let label = (model?.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty == false) ? model : host
            return await ensureAndroidTVBot(deviceID: deviceID, label: label)
        }
        #endif
        let request = DeviceBotRequest(
            key: DeviceBotKey.androidTV,
            rawName: DeviceBotText.androidTVRawName,
            description: DeviceBotText.androidTVDescription
        )
        await run(request)
        return store.bindings[DeviceBotKey.androidTV]
    }

    // MARK: Metalio E-Ink 4 Plus Device Bot (1 Device <-> 1 Dedicated Bot)

    func metalioBotID(forDeviceID deviceID: String) -> String? {
        DeviceBotKey.metalio(deviceID: deviceID).flatMap { store.bindings[$0] }
    }

    func allMetalioBotIDs() -> [String] {
        var seen = Set<String>()
        var result: [String] = []
        for (key, botID) in store.bindings.sorted(by: { $0.key < $1.key })
        where DeviceBotKey.isMetalioKey(key) {
            if seen.insert(botID).inserted {
                result.append(botID)
            }
        }
        return result
    }

    func isMetalioBot(_ botID: String) -> Bool {
        keys(forBot: botID).contains(where: DeviceBotKey.isMetalioKey)
    }

    func metalioDeviceID(forBot botID: String) -> String? {
        keys(forBot: botID).lazy.compactMap(DeviceBotKey.metalioDeviceID(inKey:)).first
    }

    func metalioKey(forBot botID: String) -> String? {
        let bound = keys(forBot: botID).filter(DeviceBotKey.isMetalioKey)
        return bound.first(where: { $0 != DeviceBotKey.metalio }) ?? bound.first
    }

    @discardableResult
    func ensureMetalioBot(host: String, deviceID: String? = nil, label: String? = nil) async -> String? {
        let trimmedHost = host.trimmingCharacters(in: .whitespacesAndNewlines)
        let canonicalHost = MetalioAppBinding.canonicalLANHostname(trimmedHost) ?? trimmedHost.lowercased()
        let explicitDeviceID = deviceID?.trimmingCharacters(in: .whitespacesAndNewlines)
        let activeMetaDeviceID: String? = {
            guard !trimmedHost.isEmpty,
                  let activeHost = MetalioTransferModel.shared.activeHost,
                  activeHost.caseInsensitiveCompare(trimmedHost) == .orderedSame else {
                return nil
            }
            return MetalioTransferModel.shared.openDeviceMeta?.deviceId
        }()
        let resolvedDeviceID = (explicitDeviceID?.isEmpty == false ? explicitDeviceID : nil)
            ?? activeMetaDeviceID

        if !canonicalHost.isEmpty, let resolvedDeviceID, !resolvedDeviceID.isEmpty {
            metalioHostDeviceIDs[canonicalHost] = resolvedDeviceID
        }

        let resolution = MetalioAppBinding.resolveBotBinding(
            host: trimmedHost,
            deviceID: resolvedDeviceID,
            knownHostDeviceIDs: metalioHostDeviceIDs,
            bindings: store.bindings
        )
        let rawName = resolution.key == DeviceBotKey.metalio
            ? DeviceBotText.metalioRawName
            : DeviceBotText.metalioName(deviceLabel: label)
        let request = DeviceBotRequest(
            key: resolution.key,
            rawName: rawName,
            description: DeviceBotText.metalioDescription,
            alias: resolution.alias
        )
        await run(request)
        return store.bindings[resolution.key]
    }

    /// Removes `metalio:` binding key(s) associated with a forgotten Metalio endpoint while
    /// preserving the Bot itself (per `device-bot.md`) and leaving sibling Metalio units untouched.
    func unbindMetalioDevice(host: String?, deviceID: String? = nil) {
        var keysToUnbind: Set<String> = []
        let trimmedHost = host?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let canonicalHost = MetalioAppBinding.canonicalLANHostname(trimmedHost) ?? trimmedHost.lowercased()
        if !trimmedHost.isEmpty, let hostKey = DeviceBotKey.metalio(deviceID: trimmedHost) {
            keysToUnbind.insert(hostKey)
        }
        let knownDeviceID = !canonicalHost.isEmpty ? metalioHostDeviceIDs.removeValue(forKey: canonicalHost) : nil
        for candidateID in [deviceID, knownDeviceID].compactMap({ $0?.trimmingCharacters(in: .whitespacesAndNewlines) })
        where !candidateID.isEmpty {
            if let devKey = DeviceBotKey.metalio(deviceID: candidateID) {
                keysToUnbind.insert(devKey)
            }
        }
        for key in keysToUnbind {
            unbindDeviceKey(key)
        }
        // device-skills.md §5: a forgotten device's skills leave with it.
        let forgotten = keysToUnbind
        Task { for key in forgotten { await DeviceSkillCache.shared.remove(device: key) } }
    }


    private func ensureLink(_ device: BLEDeviceStore.Device) async {
        guard device.state == "已连接" else { return }
        guard let key = DeviceBotKey.link(deviceID: device.linkDeviceID) else { return }
        let isBoard = TonoLinkPhoneControlSection.applies(to: device.name)
        let request = isBoard
            ? DeviceBotRequest(key: key, rawName: DeviceBotText.boardName(bleName: device.name),
                               description: DeviceBotText.boardDescription,
                               alias: DeviceBotKey.tonolink(bleName: device.name))
            : DeviceBotRequest(key: key, rawName: device.name,
                               description: DeviceBotText.linkDescription(tools: device.linkTools))
        await run(request, trackConnection: true)
    }

    private func boardLinkKey(name: String) -> String? {
        BLEDeviceStore.shared.devices.first {
            $0.name.caseInsensitiveCompare(name) == .orderedSame && !$0.linkDeviceID.isEmpty && !$0.linkTools.isEmpty
        }
            .flatMap { DeviceBotKey.link(deviceID: $0.linkDeviceID) }
    }

    private func connectedBoardLinkKey(name: String) -> String? {
        BLEDeviceStore.shared.devices.first {
            $0.state == "已连接" && $0.name.caseInsensitiveCompare(name) == .orderedSame
                && !$0.linkDeviceID.isEmpty && !$0.linkTools.isEmpty
        }.flatMap { DeviceBotKey.link(deviceID: $0.linkDeviceID) }
    }

    private func run(_ request: DeviceBotRequest, trackConnection: Bool = false) async {
        if trackConnection, !connectionGate.shouldHandle(request.key) { return }
        let outcome = await binder.ensure(request)
        if trackConnection {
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
