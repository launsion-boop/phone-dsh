// SPDX-License-Identifier: MIT
//
// device-bot-v1 (spec/device/v1/device-bot.md): key space (§3), name and description templates
// (§5) and the idempotent creation decision (§6). Pure functions; the shared golden file
// spec/device/v1/golden/device-bot-binding.jsonl runs through exactly these.

import Foundation

/// §3. A key is derived once from the device class and never edited afterwards. An input that does
/// not fit its row has no key (`nil`) and creates nothing.
public enum DeviceBotKey {
    /// Link device: lowercase `device_id` as listed by `tools/list`, no prefix, no `:`.
    public static func link(deviceID: String) -> String? {
        let value = deviceID.lowercased()
        return value.isEmpty || value.contains(":") ? nil : value
    }

    /// Standard GATT: `gatt:` + lowercase CoreBluetooth peripheral UUID (8-4-4-4-12).
    public static func gatt(peripheralUUID: String) -> String? {
        let value = peripheralUUID.lowercased()
        return isUUID(value) ? "gatt:" + value : nil
    }

    /// LAN MCP: `lan:` + canonical host, plus `:<port>` unless the port is 443. A non-canonical
    /// host is rejected, not repaired.
    public static func lan(host: String, port: Int) -> String? {
        guard DeviceBotText.isCanonicalHost(host), (1...65535).contains(port) else { return nil }
        return "lan:" + host + (port == 443 ? "" : ":\(port)")
    }

    /// TonoLink board (legacy): `tonolink:` + lowercase BLE name.
    public static func tonolink(bleName: String) -> String? {
        let value = bleName.lowercased()
        return value.isEmpty ? nil : legacyTonoLinkPrefix + value
    }

    public static let legacyTonoLinkPrefix = "tonolink:"

    /// xiaozhi-firmware-v1 §4: `xiaozhi:` + the recorded MAC, which must be lowercase
    /// `aa:bb:cc:dd:ee:ff`; any other spelling has no key.
    public static func xiaozhi(mac: String) -> String? {
        isCanonicalMAC(mac) ? "xiaozhi:" + mac : nil
    }

    /// metalio-elf-app-v1 §2: legacy constant key and per-device prefix for Metalio E-Ink 4 Plus.
    public static let metalio = "metalio:eink4plus"
    public static let metalioPrefix = "metalio:"

    /// Per-device key for a Metalio E-Ink 4 Plus (`metalio:<normalized-id>`).
    public static func metalio(deviceID: String) -> String? {
        normalizeDeviceID(deviceID).map { metalioPrefix + $0 }
    }

    /// True for both the legacy `metalio:eink4plus` key and per-device `metalio:<id>` keys.
    public static func isMetalioKey(_ key: String) -> Bool {
        key == Self.metalio || key.hasPrefix(metalioPrefix)
    }

    /// Returns the device ID suffix after `metalio:`; `nil` for legacy `metalio:eink4plus` or unrelated keys.
    public static func metalioDeviceID(inKey key: String) -> String? {
        guard key != Self.metalio, key.hasPrefix(metalioPrefix) else { return nil }
        let suffix = String(key.dropFirst(metalioPrefix.count))
        return suffix.isEmpty ? nil : suffix
    }

    /// Legacy constant key for a single LAN ADB Android TV / device.
    public static let androidTV = "adb:tv"
    public static let androidTVPrefix = "adb:tv:"

    /// Per-device key for a LAN ADB Android TV / device (`adb:tv:<normalized-id>`).
    public static func androidTV(deviceID: String) -> String? {
        normalizeDeviceID(deviceID).map { androidTVPrefix + $0 }
    }

    /// True for both the legacy `adb:tv` key and per-device `adb:tv:<id>` keys.
    public static func isAndroidTVKey(_ key: String) -> Bool {
        key == Self.androidTV || key.hasPrefix(androidTVPrefix)
    }

    /// Returns the device ID suffix after `adb:tv:`; `nil` for legacy `adb:tv` or unrelated keys.
    public static func androidTVDeviceID(inKey key: String) -> String? {
        guard key.hasPrefix(androidTVPrefix) else { return nil }
        let suffix = String(key.dropFirst(androidTVPrefix.count))
        return suffix.isEmpty ? nil : suffix
    }

    /// Normalizes a hardware identifier (host:port, serial, MAC, BLE name) into a stable ASCII key
    /// segment: lowercase, trim whitespace, replace non `[a-z0-9._-]` with `-`, collapse/trim `-`.
    private static func normalizeDeviceID(_ raw: String) -> String? {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard !trimmed.isEmpty else { return nil }
        var out = String.UnicodeScalarView()
        var lastWasDash = false
        for scalar in trimmed.unicodeScalars {
            let v = scalar.value
            let allowed = (v >= 0x61 && v <= 0x7A) || (v >= 0x30 && v <= 0x39)
                || scalar == "." || scalar == "_" || scalar == "-"
            if allowed {
                if scalar == "-" {
                    if lastWasDash { continue }
                    lastWasDash = true
                } else {
                    lastWasDash = false
                }
                out.append(scalar)
            } else if !lastWasDash {
                out.append("-")
                lastWasDash = true
            }
        }
        let scalars = Array(out)
        var start = 0
        var end = scalars.count
        while start < end, scalars[start] == "-" { start += 1 }
        while end > start, scalars[end - 1] == "-" { end -= 1 }
        guard start < end else { return nil }
        var view = String.UnicodeScalarView()
        view.append(contentsOf: scalars[start..<end])
        return String(view)
    }

    /// Lowercase `aa:bb:cc:dd:ee:ff`, six hex pairs separated by `:`.
    public static func isCanonicalMAC(_ value: String) -> Bool {
        let scalars = Array(value.unicodeScalars)
        guard scalars.count == 17 else { return false }
        for (index, scalar) in scalars.enumerated() {
            if index % 3 == 2 {
                if scalar != ":" { return false }
            } else if !DeviceBotText.isLowerHex(scalar) {
                return false
            }
        }
        return true
    }

    /// The BLE name inside a legacy key; `nil` for any other key.
    public static func tonolinkName(inKey key: String) -> String? {
        key.hasPrefix(legacyTonoLinkPrefix) ? String(key.dropFirst(legacyTonoLinkPrefix.count)) : nil
    }

    private static func isUUID(_ value: String) -> Bool {
        let scalars = Array(value.unicodeScalars)
        guard scalars.count == 36 else { return false }
        for (index, scalar) in scalars.enumerated() {
            if [8, 13, 18, 23].contains(index) {
                if scalar != "-" { return false }
            } else if !DeviceBotText.isLowerHex(scalar) {
                return false
            }
        }
        return true
    }
}

/// §5. Bot name and description come from fixed templates; no device-reported free text reaches
/// the description.
public enum DeviceBotText {
    public static let nameMaxScalars = 60
    public static let fallbackName = "设备助手"
    public static let boardName = "小智Link"
    public static let boardDescription =
        "通过小智 Link 帮你操作这台 iPhone：打开 App、点按、输入、看屏幕，也能调板子的灯效。对板子说「你好小智」就会找我。"

    /// Dedicated XiaoZhi Link Bot name with its hardware suffix (`小智Link-7356`), falling back
    /// to `小智Link` when `bleName` carries no usable suffix (device-bot.md §5).
    public static func boardName(bleName: String) -> String {
        guard let suffix = hardwareSuffix(from: bleName) else { return boardName }
        return "\(boardName)-\(suffix)"
    }

    /// Fixed GATT label order; other profile names are ignored.
    public static let gattLabels: [(profile: String, label: String)] = [
        ("battery", "电池"), ("temperature", "温度"), ("humidity", "湿度"),
        ("manufacturer", "厂商"), ("model", "型号"), ("alert", "提醒"),
    ]

    /// Steps 1-5 of §5 without the collision suffix.
    public static func sanitizedName(_ raw: String) -> String {
        var scalars = String.UnicodeScalarView()
        var lastWasSpace = false
        for scalar in raw.precomposedStringWithCanonicalMapping.unicodeScalars {
            let mapped: Unicode.Scalar
            switch scalar.properties.generalCategory {
            case .format: continue
            case .control, .lineSeparator, .paragraphSeparator, .spaceSeparator: mapped = " "
            default: mapped = scalar
            }
            if mapped == " " {
                if lastWasSpace { continue }
                lastWasSpace = true
            } else {
                lastWasSpace = false
            }
            scalars.append(mapped)
        }
        let kept = trimSpaces(Array(scalars)).prefix(nameMaxScalars)
        let text = trimSpaces(Array(kept))
        let name = stringOf(text)
        return text.isEmpty || isTechnicalID(name) ? fallbackName : name
    }

    /// §5 step 5: a sanitized name that is a technical id, not a name a customer would read:
    /// it starts with `PDSH-` (ASCII case-insensitive), or is 4 or more ASCII hex digits only,
    /// or is a MAC-like `XX:XX:XX…`/`XX-XX-XX…` (three or more hex pairs).
    public static func isTechnicalID(_ name: String) -> Bool {
        let scalars = Array(name.unicodeScalars)
        if scalars.count >= 5, scalars.prefix(5).map({ Character($0).lowercased() }).joined() == "pdsh-" { return true }
        func isHex(_ s: Unicode.Scalar) -> Bool { isLowerHex(s) || (s.value >= 0x41 && s.value <= 0x46) }
        if scalars.count >= 4, scalars.allSatisfy(isHex) { return true }
        // pairs separated by one ':' or one '-': length 3n-1, n >= 3
        if scalars.count >= 8, (scalars.count + 1) % 3 == 0 {
            for (i, s) in scalars.enumerated() {
                if i % 3 == 2 { if s != ":" && s != "-" { return false } } else if !isHex(s) { return false }
            }
            return true
        }
        return false
    }

    /// The full name: sanitized, then ` 2`, ` 3`… (smallest free number >= 2) when another Bot
    /// already has exactly that name; the base is shortened so the whole stays within 60 scalars.
    public static func name(_ raw: String, rosterNames: [String]) -> String {
        let base = sanitizedName(raw)
        let taken = Set(rosterNames.map { Array($0.unicodeScalars).map(\.value) })
        func isTaken(_ candidate: String) -> Bool { taken.contains(candidate.unicodeScalars.map(\.value)) }
        if !isTaken(base) { return base }
        let baseScalars = Array(base.unicodeScalars)
        var number = 2
        while true {
            let suffix = " \(number)"
            let room = max(0, nameMaxScalars - suffix.unicodeScalars.count)
            let candidate = stringOf(trimSpaces(Array(baseScalars.prefix(room)))) + suffix
            if !isTaken(candidate) { return candidate }
            number += 1
        }
    }

    /// The device-app tools; a device whose `tools/list` has all of them is device-app capable.
    public static let deviceAppTools: Set<String> = [
        "app.info", "app.begin", "app.put", "app.abort", "app.commit", "app.run", "app.stop", "app.remove",
    ]
    public static let deviceAppLinkDescription =
        "管理一台设备，可以帮你写小应用装到设备上（比如计时器、计数器）。装之前会先问你。"

    public static func linkDescription(tools: [String]) -> String {
        if deviceAppTools.isSubset(of: Set(tools)) { return deviceAppLinkDescription }
        var seen = Set<String>()
        var listed: [String] = []
        for tool in tools where isToolName(tool) && seen.insert(tool).inserted {
            listed.append(tool)
            if listed.count == 8 { break }
        }
        return "管理一台通过 Link 连接的设备。" + (listed.isEmpty ? "" : "可用工具：" + listed.joined(separator: "、") + "。")
    }

    public static func gattDescription(profiles: [String]) -> String {
        let granted = Set(profiles)
        let labels = gattLabels.filter { granted.contains($0.profile) }.map(\.label)
        return "管理一台标准蓝牙设备。" + (labels.isEmpty ? "" : "已授权：" + labels.joined(separator: "、") + "。")
    }

    public static func lanDescription(host: String) -> String {
        "管理一台局域网设备" + (isCanonicalHost(host) ? "（\(host)）" : "") + "。"
    }

    /// xiaozhi-firmware-v1 §4: raw name `小智 ` + the last two octets upper-cased without the
    /// colon; the caller still runs `name(_:rosterNames:)`. nil for a non-canonical MAC.
    public static func xiaozhiRawName(mac: String) -> String? {
        guard DeviceBotKey.isCanonicalMAC(mac) else { return nil }
        return "小智 " + mac.suffix(5).replacingOccurrences(of: ":", with: "").uppercased()
    }

    /// xiaozhi-firmware-v1 §4: the fixed description; no device-supplied text enters it.
    public static func xiaozhiDescription(mac: String) -> String? {
        guard DeviceBotKey.isCanonicalMAC(mac) else { return nil }
        return "管理一台小智设备（\(mac)）：可以导出和修改固件源码、在这台 iPhone 上编译，并通过 Wi-Fi 刷入新固件。刷入前会先问你。"
    }

    /// metalio-elf-app-v1 §2: raw name passed through `name(_:rosterNames:)`.
    public static let metalioRawName = "Metalio 墨水屏"

    /// metalio-elf-app-v1 §2: fixed description; no device-supplied text enters it.
    public static let metalioDescription =
        "管理一台 Metalio E-Ink 4 Plus（ESP32-S31，4.7 寸墨水屏）：可以通过对话编写 C 语言原生应用、在手机本地编译（RISC-V ilp32f）并无线安装、查看或删除应用。安装和删除前都会先问你确认。"

    /// Android TV / LAN ADB Device Bot: raw name passed through `name(_:rosterNames:)`.
    public static let androidTVRawName = "Android 电视"

    /// Android TV / LAN ADB Device Bot: fixed description; no device-supplied text enters it.
    public static let androidTVDescription =
        "管理一台通过局域网 ADB 连接的 Android 电视或设备：可以截屏、查看界面、列出/启动/安装/卸载应用、按键遥控、点按滑动、输入文字、执行 ADB Shell 命令、传输文件；还能一键安装 PlayOnTV 玩体感游戏、开发电视应用，并帮你关掉电视里的广告应用。"

    /// Maximum scalar length kept for a hardware suffix in a Device Bot name.
    public static let hardwareSuffixMaxScalars = 16

    /// Extracts a clean, short hardware suffix for 1-device-1-Bot naming.
    public static func hardwareSuffix(from raw: String) -> String? {
        let cleaned = sanitizeSuffixText(raw)
        guard !cleaned.isEmpty else { return nil }
        let lower = cleaned.lowercased()

        // Canonical MAC -> last two octets uppercased (e.g. "EEFF").
        if DeviceBotKey.isCanonicalMAC(lower) {
            return lower.suffix(5).replacingOccurrences(of: ":", with: "").uppercased()
        }

        // Known product/BLE prefixes whose suffix follows `-`, `_`, or space.
        let strippedPrefixes = [
            "phoneagent",
            "tonolink",
            "小智link",
            "小智 link",
            "xiaozhi link",
            "xiaozhilink",
            "xiaozhi",
            "android 电视",
            "android tv",
            "androidtv",
            "pdsh",
        ]

        var candidate = cleaned
        for prefix in strippedPrefixes {
            if lower == prefix {
                return nil
            }
            if lower.hasPrefix(prefix) {
                let afterPrefix = cleaned.dropFirst(prefix.count)
                if let first = afterPrefix.first, first == "-" || first == "_" || first == " " || first == ":" {
                    // For prefixed hardware names like PhoneAgent-7356 or TonoLink_9A02,
                    // take the segment after the last `-` or `_` when present, otherwise after separator.
                    let remainder = trimSuffixPunctuation(String(afterPrefix))
                    if let lastSep = remainder.lastIndex(where: { $0 == "-" || $0 == "_" }) {
                        let tail = trimSuffixPunctuation(String(remainder[remainder.index(after: lastSep)...]))
                        candidate = tail.isEmpty ? remainder : tail
                    } else {
                        candidate = remainder
                    }
                    break
                }
            }
        }

        candidate = trimSuffixPunctuation(candidate)
        guard !candidate.isEmpty else { return nil }
        let capped = Array(candidate.unicodeScalars.prefix(hardwareSuffixMaxScalars))
        let result = trimSuffixPunctuation(stringOf(capped))
        guard !result.isEmpty else { return nil }
        if strippedPrefixes.contains(result.lowercased()) { return nil }
        return result
    }

    /// Dedicated Android TV Bot name with hardware/model suffix (e.g. `Android 电视-MiTV-ASTP0`),
    /// falling back to `Android 电视` when no usable label is available.
    public static func androidTVName(deviceLabel: String?) -> String {
        guard let deviceLabel,
              let suffix = hardwareSuffix(from: deviceLabel),
              suffix != androidTVRawName else {
            return androidTVRawName
        }
        return "\(androidTVRawName)-\(suffix)"
    }

    /// Dedicated Metalio E-Ink 4 Plus Bot name with optional suffix (e.g. `Metalio 墨水屏-2CC6`),
    /// falling back to `Metalio 墨水屏` when no usable label is available.
    public static func metalioName(deviceLabel: String?) -> String {
        guard let deviceLabel,
              let suffix = hardwareSuffix(from: deviceLabel),
              suffix.caseInsensitiveCompare(metalioRawName) != .orderedSame else {
            return metalioRawName
        }
        return "\(metalioRawName)-\(suffix)"
    }

    private static func sanitizeSuffixText(_ raw: String) -> String {
        var scalars = String.UnicodeScalarView()
        var lastWasSpace = false
        for scalar in raw.precomposedStringWithCanonicalMapping.unicodeScalars {
            let mapped: Unicode.Scalar
            switch scalar.properties.generalCategory {
            case .format: continue
            case .control, .lineSeparator, .paragraphSeparator, .spaceSeparator: mapped = " "
            default: mapped = scalar
            }
            if mapped == " " {
                if lastWasSpace { continue }
                lastWasSpace = true
            } else {
                lastWasSpace = false
            }
            scalars.append(mapped)
        }
        return stringOf(trimSpaces(Array(scalars)))
    }

    private static func trimSuffixPunctuation(_ value: String) -> String {
        var scalars = Array(value.unicodeScalars)
        func isTrim(_ s: Unicode.Scalar) -> Bool {
            s == " " || s == "-" || s == "_" || s == ":" || s == "/"
        }
        while let first = scalars.first, isTrim(first) { scalars.removeFirst() }
        while let last = scalars.last, isTrim(last) { scalars.removeLast() }
        return stringOf(scalars)
    }

    /// `^[a-z0-9_.-]{1,64}$`, strict (no trailing-newline allowance).
    public static func isToolName(_ value: String) -> Bool {
        let scalars = Array(value.unicodeScalars)
        guard (1...64).contains(scalars.count) else { return false }
        return scalars.allSatisfy { isLowerAlnum($0) || $0 == "_" || $0 == "." || $0 == "-" }
    }

    /// `^[a-z0-9]([a-z0-9.-]{0,251}[a-z0-9])?$`, strict.
    public static func isCanonicalHost(_ value: String) -> Bool {
        let scalars = Array(value.unicodeScalars)
        guard (1...253).contains(scalars.count),
              isLowerAlnum(scalars[0]), isLowerAlnum(scalars[scalars.count - 1]) else { return false }
        return scalars.allSatisfy { isLowerAlnum($0) || $0 == "." || $0 == "-" }
    }

    static func isLowerAlnum(_ s: Unicode.Scalar) -> Bool {
        (s.value >= 0x61 && s.value <= 0x7A) || (s.value >= 0x30 && s.value <= 0x39)
    }

    static func isLowerHex(_ s: Unicode.Scalar) -> Bool {
        (s.value >= 0x61 && s.value <= 0x66) || (s.value >= 0x30 && s.value <= 0x39)
    }

    private static func trimSpaces(_ scalars: [Unicode.Scalar]) -> [Unicode.Scalar] {
        var start = 0, end = scalars.count
        while start < end, scalars[start] == " " { start += 1 }
        while end > start, scalars[end - 1] == " " { end -= 1 }
        return Array(scalars[start..<end])
    }

    private static func stringOf(_ scalars: [Unicode.Scalar]) -> String {
        var view = String.UnicodeScalarView()
        view.append(contentsOf: scalars)
        return String(view)
    }
}

/// §6 state: the two persisted maps plus the facts the decision reads.
public struct DeviceBotState: Equatable, Sendable {
    public var bindings: [String: String]
    public var intents: [String: String]
    public var roster: Set<String>
    /// creation id to Bot id, from the durable `teammate.created` rows.
    public var created: [String: String]

    public init(bindings: [String: String] = [:], intents: [String: String] = [:],
                roster: Set<String> = [], created: [String: String] = [:]) {
        self.bindings = bindings
        self.intents = intents
        self.roster = roster
        self.created = created
    }
}

public enum DeviceBotAction: Equatable, Sendable {
    case none
    case bind(bot: String)
    case create(creationID: String)
}

/// §6. Names and descriptions never identify a Bot; only the binding and the creation id do.
public enum DeviceBotBinding {
    /// Returns the action and the state to persist **before** acting (an intent is recorded
    /// before the Bot is created). Entries of unknown keys are never touched.
    public static func decide(_ state: DeviceBotState, key: String, newCreationID: String,
                              alias: String? = nil) -> (action: DeviceBotAction, state: DeviceBotState) {
        var next = state
        if let bound = next.bindings[key], next.roster.contains(bound) { return (.none, next) }
        next.bindings[key] = nil   // a stale binding is dropped first
        if let alias, let aliased = next.bindings[alias], next.roster.contains(aliased) {
            next.bindings[key] = aliased
            return (.bind(bot: aliased), next)
        }
        if let creationID = next.intents[key] {
            if let bot = next.created[creationID], next.roster.contains(bot) {
                next.bindings[key] = bot
                next.intents[key] = nil
                return (.bind(bot: bot), next)
            }
            return (.create(creationID: creationID), next)
        }
        next.intents[key] = newCreationID
        return (.create(creationID: newCreationID), next)
    }

    /// After a successful create.
    public static func complete(_ state: DeviceBotState, key: String, bot: String) -> DeviceBotState {
        var next = state
        next.bindings[key] = bot
        next.intents[key] = nil
        return next
    }

    /// Legacy alias migration rule for per-device Android TV keys (`adb:tv:<id>`):
    /// returns `DeviceBotKey.androidTV` ONLY when no other `adb:tv:*` key is already bound in
    /// `bindings`, so the user's first TV smoothly migrates its existing Bot while a 2nd/3rd TV
    /// always creates a dedicated Bot.
    public static func androidTVLegacyAlias(forKey key: String, bindings: [String: String]) -> String? {
        guard key.hasPrefix(DeviceBotKey.androidTVPrefix), key.count > DeviceBotKey.androidTVPrefix.count else {
            return nil
        }
        let hasOtherSpecific = bindings.keys.contains {
            $0.hasPrefix(DeviceBotKey.androidTVPrefix) && $0 != key
        }
        return hasOtherSpecific ? nil : DeviceBotKey.androidTV
    }

    public static func metalioLegacyAlias(forKey key: String, bindings: [String: String]) -> String? {
        guard key.hasPrefix(DeviceBotKey.metalioPrefix),
              key != DeviceBotKey.metalio,
              key.count > DeviceBotKey.metalioPrefix.count else {
            return nil
        }
        let hasOtherSpecific = bindings.keys.contains {
            $0.hasPrefix(DeviceBotKey.metalioPrefix) && $0 != DeviceBotKey.metalio && $0 != key
        }
        return hasOtherSpecific ? nil : DeviceBotKey.metalio
    }
}
