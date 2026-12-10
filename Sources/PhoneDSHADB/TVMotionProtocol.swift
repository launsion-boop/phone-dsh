// SPDX-License-Identifier: MIT
import Foundation

/// GameOnTV External Phone IMU Protocol v1 (`0x02 / 0x21`).
///
/// Implements the exact 40-byte binary wire format, WebSocket control JSON messages
/// (`hello`, `button`, `ping` / `welcome`, `role`, `pong`), and CoreMotion coordinate
/// conversion (`phone_portrait`, upright stationary = `(0, +1.0, 0)` g).
public enum TVMotionProtocol {
    public static let protocolVersion: Int = 1
    public static let defaultWSPort: Int = 47893
    public static let defaultUDPPort: UInt16 = 47894
    public static let defaultSampleRateHz: Int = 100
    public static let binaryMagic: UInt8 = 0x02
    public static let binaryTypeIMU: UInt8 = 0x21
    public static let binaryFrameLength: Int = 40
    public static let accelScaleLSBPerG: Double = 8192.0
    public static let gyroScaleLSBPerDPS: Double = 16.384
    public static let swingJoinThresholdDPS: Double = 220.0
    public static let radToDeg: Double = 180.0 / Double.pi

    public enum Button: String, Sendable, Equatable, CaseIterable {
        case primary
        case secondary

        public var maskBit: UInt8 {
            switch self {
            case .primary: return 0x01
            case .secondary: return 0x02
            }
        }
    }

    public enum ButtonAction: String, Sendable, Equatable {
        case down
        case up
    }

    public enum AssignedRole: String, Sendable, Equatable {
        case racket
        case leftHand
        case rightHand

        public var defaultLabel: String {
            switch self {
            case .racket: return "Racket"
            case .leftHand: return "Left Hand"
            case .rightHand: return "Right Hand"
            }
        }

        public var localizedLabel: String {
            switch self {
            case .racket: return "主球拍 · 1P"
            case .leftHand: return "左手 · 1P"
            case .rightHand: return "右手 · 2P"
            }
        }
    }

    public struct Flags: OptionSet, Sendable, Equatable {
        public let rawValue: UInt8
        public init(rawValue: UInt8) { self.rawValue = rawValue }

        /// Bit 0 = 1: coordinates are already in `sticks3_board` (otherwise `phone_portrait`).
        public static let sticks3BoardAxes = Flags(rawValue: 0x01)
        /// Bit 1 = 1: acceleration is gravity-only (otherwise total proper accel `gravity + linearAccel`).
        public static let gravityOnly = Flags(rawValue: 0x02)
    }

    public struct Sample: Sendable, Equatable {
        public let axG: Double
        public let ayG: Double
        public let azG: Double
        public let gxDPS: Double
        public let gyDPS: Double
        public let gzDPS: Double
        public let timestampMs: UInt32
        public let flags: Flags

        public init(
            axG: Double, ayG: Double, azG: Double,
            gxDPS: Double, gyDPS: Double, gzDPS: Double,
            timestampMs: UInt32,
            flags: Flags = []
        ) {
            self.axG = axG
            self.ayG = ayG
            self.azG = azG
            self.gxDPS = gxDPS
            self.gyDPS = gyDPS
            self.gzDPS = gzDPS
            self.timestampMs = timestampMs
            self.flags = flags
        }

        /// Total gyro angular velocity magnitude in deg/s (Swing-to-Join threshold >= 220 dps).
        public var gyroMagnitudeDPS: Double {
            (gxDPS * gxDPS + gyDPS * gyDPS + gzDPS * gzDPS).squareRoot()
        }

        /// Converts iOS CoreMotion `CMDeviceMotion` values into `phone_portrait` protocol units.
        ///
        /// CRITICAL: iOS CoreMotion reports upright stationary gravity as `(0, -1, 0)` g,
        /// which is inverted relative to `phone_portrait` `(0, +1, 0)` g, so all 3 accel axes
        /// MUST be negated. Gyroscope follows the same right-hand rule and MUST NOT be negated.
        public static func fromCoreMotion(
            gravityX: Double, gravityY: Double, gravityZ: Double,
            userAccelX: Double, userAccelY: Double, userAccelZ: Double,
            rotationRateXRadS: Double, rotationRateYRadS: Double, rotationRateZRadS: Double,
            timestampSeconds: Double
        ) -> Sample {
            let ms = UInt32(truncatingIfNeeded: Int64((timestampSeconds * 1000.0).rounded(.towardZero)))
            return Sample(
                axG: -(gravityX + userAccelX),
                ayG: -(gravityY + userAccelY),
                azG: -(gravityZ + userAccelZ),
                gxDPS: rotationRateXRadS * radToDeg,
                gyDPS: rotationRateYRadS * radToDeg,
                gzDPS: rotationRateZRadS * radToDeg,
                timestampMs: ms,
                flags: []
            )
        }
    }

    public enum ServerMessage: Sendable, Equatable {
        case welcome(deviceID: String, assignedRole: AssignedRole?, sampleRateHz: Int, udpPort: UInt16)
        case role(role: AssignedRole?, label: String)
        case pong(clientTimeMs: Int64, serverTimeMs: Int64?)
    }

    /// Clamps a scaled floating-point reading into signed 16-bit integer range without wraparound.
    public static func clampInt16(_ value: Double) -> Int16 {
        guard value.isFinite else { return 0 }
        let rounded = value.rounded()
        if rounded <= Double(Int16.min) { return Int16.min }
        if rounded >= Double(Int16.max) { return Int16.max }
        return Int16(rounded)
    }

    /// Packs a 40-byte Format A binary frame (`0x02 0x21`, LE payload + 16-byte BE RFC 4122 UUID).
    public static func packBinaryFrame(
        seq: UInt16,
        sample: Sample,
        buttonsMask: UInt8,
        deviceUUID: UUID
    ) -> Data {
        var data = Data(capacity: binaryFrameLength)
        data.append(binaryMagic)
        data.append(binaryTypeIMU)

        var seqLE = seq.littleEndian
        var tsLE = sample.timestampMs.littleEndian
        var axLE = clampInt16(sample.axG * accelScaleLSBPerG).littleEndian
        var ayLE = clampInt16(sample.ayG * accelScaleLSBPerG).littleEndian
        var azLE = clampInt16(sample.azG * accelScaleLSBPerG).littleEndian
        var gxLE = clampInt16(sample.gxDPS * gyroScaleLSBPerDPS).littleEndian
        var gyLE = clampInt16(sample.gyDPS * gyroScaleLSBPerDPS).littleEndian
        var gzLE = clampInt16(sample.gzDPS * gyroScaleLSBPerDPS).littleEndian
        var reservedLE: UInt16 = 0

        withUnsafeBytes(of: &seqLE) { data.append(contentsOf: $0) }
        withUnsafeBytes(of: &tsLE) { data.append(contentsOf: $0) }
        withUnsafeBytes(of: &axLE) { data.append(contentsOf: $0) }
        withUnsafeBytes(of: &ayLE) { data.append(contentsOf: $0) }
        withUnsafeBytes(of: &azLE) { data.append(contentsOf: $0) }
        withUnsafeBytes(of: &gxLE) { data.append(contentsOf: $0) }
        withUnsafeBytes(of: &gyLE) { data.append(contentsOf: $0) }
        withUnsafeBytes(of: &gzLE) { data.append(contentsOf: $0) }
        data.append(sample.flags.rawValue & 0x03)
        data.append(buttonsMask & 0x03)
        withUnsafeBytes(of: &reservedLE) { data.append(contentsOf: $0) }

        var rawUUID = deviceUUID.uuid
        withUnsafeBytes(of: &rawUUID) { data.append(contentsOf: $0) }
        return data
    }

    public static func encodeHelloJSON(
        deviceUUID: UUID,
        name: String,
        sampleRateHz: Int = defaultSampleRateHz,
        axes: String = "phone_portrait"
    ) -> String? {
        let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
        let payload: [String: Any] = [
            "type": "hello",
            "protocol": protocolVersion,
            "deviceId": deviceUUID.uuidString.uppercased(),
            "name": trimmed.isEmpty ? "Phone" : trimmed,
            "sampleRateHz": sampleRateHz,
            "axes": axes,
        ]
        return encodeJSON(payload)
    }

    public static func encodeButtonJSON(
        deviceUUID: UUID,
        button: Button,
        action: ButtonAction,
        timestampMs: UInt32
    ) -> String? {
        let payload: [String: Any] = [
            "type": "button",
            "deviceId": deviceUUID.uuidString.uppercased(),
            "button": button.rawValue,
            "action": action.rawValue,
            "ts_ms": timestampMs,
        ]
        return encodeJSON(payload)
    }

    public static func encodePingJSON(clientTimeMs: Int64) -> String? {
        encodeJSON([
            "type": "ping",
            "clientTime": clientTimeMs,
        ])
    }

    public static func decodeServerMessage(_ text: String) -> ServerMessage? {
        guard let data = text.data(using: .utf8),
              let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let type = obj["type"] as? String else {
            return nil
        }
        switch type {
        case "welcome":
            let deviceID = (obj["deviceId"] as? String)?.uppercased() ?? ""
            let role = (obj["assignedRole"] as? String).flatMap(AssignedRole.init(rawValue:))
            let hz = (obj["sampleRateHz"] as? NSNumber)?.intValue ?? defaultSampleRateHz
            let rawPort = (obj["udpPort"] as? NSNumber)?.intValue ?? Int(defaultUDPPort)
            let udpPort = (1...65535).contains(rawPort) ? UInt16(rawPort) : defaultUDPPort
            return .welcome(deviceID: deviceID, assignedRole: role, sampleRateHz: hz, udpPort: udpPort)

        case "role":
            let role = (obj["role"] as? String).flatMap(AssignedRole.init(rawValue:))
            let label = (obj["label"] as? String) ?? role?.defaultLabel ?? "TV Ready"
            return .role(role: role, label: label)

        case "pong":
            guard let clientTime = (obj["clientTime"] as? NSNumber)?.int64Value else { return nil }
            let serverTime = (obj["serverTime"] as? NSNumber)?.int64Value
            return .pong(clientTimeMs: clientTime, serverTimeMs: serverTime)

        default:
            return nil
        }
    }

    public static func updateButtonsMask(_ mask: UInt8, button: Button, action: ButtonAction) -> UInt8 {
        switch action {
        case .down: return mask | button.maskBit
        case .up: return mask & ~button.maskBit
        }
    }

    // MARK: - Cemuhook DSU v1001 (PLAYONTV_PROTOCOL.md §3, UDP 26760)

    public static let dsuDefaultPort: UInt16 = 26760
    public static let dsuVersion: UInt16 = 1001
    public static let dsuMessageData: UInt32 = 0x0010_0002
    public static let dsuPacketLength: Int = 100
    public static let dsuLengthField: UInt16 = 84

    public enum DsuButton: Sendable, Equatable, CaseIterable {
        case dpadLeft, dpadDown, dpadRight, dpadUp
        case options, r3, l3, share
        case y, b, a, x, r1, l1, r2, l2
        case home
    }

    public struct DsuGamepadState: Sendable, Equatable {
        public var slot: UInt8
        public var buttons1: UInt8
        public var buttons2: UInt8
        public var homeButton: UInt8
        public var touchButton: UInt8
        public var leftStickX: UInt8
        public var leftStickY: UInt8
        public var rightStickX: UInt8
        public var rightStickY: UInt8
        public var l2Analog: UInt8
        public var r2Analog: UInt8
        public var battery: UInt8
        public var connected: Bool

        public init(
            slot: UInt8 = 0,
            buttons1: UInt8 = 0,
            buttons2: UInt8 = 0,
            homeButton: UInt8 = 0,
            touchButton: UInt8 = 0,
            leftStickX: UInt8 = 128,
            leftStickY: UInt8 = 128,
            rightStickX: UInt8 = 128,
            rightStickY: UInt8 = 128,
            l2Analog: UInt8 = 0,
            r2Analog: UInt8 = 0,
            battery: UInt8 = 0x05,
            connected: Bool = true
        ) {
            self.slot = min(slot, 3)
            self.buttons1 = buttons1
            self.buttons2 = buttons2
            self.homeButton = homeButton
            self.touchButton = touchButton
            self.leftStickX = leftStickX
            self.leftStickY = leftStickY
            self.rightStickX = rightStickX
            self.rightStickY = rightStickY
            self.l2Analog = l2Analog
            self.r2Analog = r2Analog
            self.battery = battery
            self.connected = connected
        }

        public func isPressed(_ button: DsuButton) -> Bool {
            switch button {
            case .dpadLeft: return (buttons1 & 0x80) != 0
            case .dpadDown: return (buttons1 & 0x40) != 0
            case .dpadRight: return (buttons1 & 0x20) != 0
            case .dpadUp: return (buttons1 & 0x10) != 0
            case .options: return (buttons1 & 0x08) != 0
            case .r3: return (buttons1 & 0x04) != 0
            case .l3: return (buttons1 & 0x02) != 0
            case .share: return (buttons1 & 0x01) != 0
            case .y: return (buttons2 & 0x80) != 0
            case .b: return (buttons2 & 0x40) != 0
            case .a: return (buttons2 & 0x20) != 0
            case .x: return (buttons2 & 0x10) != 0
            case .r1: return (buttons2 & 0x08) != 0
            case .l1: return (buttons2 & 0x04) != 0
            case .r2: return (buttons2 & 0x02) != 0 || r2Analog > 127
            case .l2: return (buttons2 & 0x01) != 0 || l2Analog > 127
            case .home: return homeButton != 0
            }
        }

        public mutating func setButton(_ button: DsuButton, pressed: Bool) {
            func apply(_ target: inout UInt8, _ bit: UInt8) {
                if pressed { target |= bit } else { target &= ~bit }
            }
            switch button {
            case .dpadLeft: apply(&buttons1, 0x80)
            case .dpadDown: apply(&buttons1, 0x40)
            case .dpadRight: apply(&buttons1, 0x20)
            case .dpadUp: apply(&buttons1, 0x10)
            case .options: apply(&buttons1, 0x08)
            case .r3: apply(&buttons1, 0x04)
            case .l3: apply(&buttons1, 0x02)
            case .share: apply(&buttons1, 0x01)
            case .y: apply(&buttons2, 0x80)
            case .b: apply(&buttons2, 0x40)
            case .a: apply(&buttons2, 0x20)
            case .x: apply(&buttons2, 0x10)
            case .r1: apply(&buttons2, 0x08)
            case .l1: apply(&buttons2, 0x04)
            case .r2:
                apply(&buttons2, 0x02)
                r2Analog = pressed ? 255 : 0
            case .l2:
                apply(&buttons2, 0x01)
                l2Analog = pressed ? 255 : 0
            case .home:
                homeButton = pressed ? 1 : 0
            }
        }

        public mutating func releaseAll() {
            buttons1 = 0
            buttons2 = 0
            homeButton = 0
            touchButton = 0
            leftStickX = 128
            leftStickY = 128
            rightStickX = 128
            rightStickY = 128
            l2Analog = 0
            r2Analog = 0
        }
    }

    public static func dsuMacBytes(from uuid: UUID) -> [UInt8] {
        let u = uuid.uuid
        return [(u.0 & 0xFE) | 0x02, u.1, u.2, u.3, u.4, u.5]
    }

    public static func dsuServerId(from uuid: UUID) -> UInt32 {
        let u = uuid.uuid
        let id = UInt32(u.12) | (UInt32(u.13) << 8) | (UInt32(u.14) << 16) | (UInt32(u.15) << 24)
        return id == 0 ? 0x504C_4159 : id
    }

    /// Standard IEEE 802.3 CRC32 (matches `java.util.zip.CRC32` and Python `zlib.crc32`).
    public static func ieeeCrc32(_ bytes: [UInt8]) -> UInt32 {
        var crc: UInt32 = 0xFFFF_FFFF
        for b in bytes {
            crc ^= UInt32(b)
            for _ in 0..<8 {
                if (crc & 1) != 0 {
                    crc = (crc >> 1) ^ 0xEDB8_8320
                } else {
                    crc >>= 1
                }
            }
        }
        return ~crc
    }

    /// Packs a standard 100-byte little-endian Cemuhook `DSUS 0x100002` controller + 6-axis IMU packet.
    public static func packDsuDataPacket(
        serverId: UInt32,
        packetNumber: UInt32,
        mac6Bytes: [UInt8],
        gamepad: DsuGamepadState,
        sample: Sample,
        timestampUs: UInt64
    ) -> Data {
        var buf = [UInt8](repeating: 0, count: dsuPacketLength)
        // Magic "DSUS"
        buf[0] = 0x44; buf[1] = 0x53; buf[2] = 0x55; buf[3] = 0x53

        func putU16(_ offset: Int, _ value: UInt16) {
            buf[offset] = UInt8(value & 0xFF)
            buf[offset + 1] = UInt8((value >> 8) & 0xFF)
        }
        func putU32(_ offset: Int, _ value: UInt32) {
            buf[offset] = UInt8(value & 0xFF)
            buf[offset + 1] = UInt8((value >> 8) & 0xFF)
            buf[offset + 2] = UInt8((value >> 16) & 0xFF)
            buf[offset + 3] = UInt8((value >> 24) & 0xFF)
        }
        func putU64(_ offset: Int, _ value: UInt64) {
            for i in 0..<8 {
                buf[offset + i] = UInt8((value >> (i * 8)) & 0xFF)
            }
        }
        func putFloat(_ offset: Int, _ value: Double) {
            let f: Float = value.isFinite ? Float(value) : 0
            putU32(offset, f.bitPattern)
        }

        putU16(4, dsuVersion)
        putU16(6, dsuLengthField)
        putU32(8, 0) // CRC32 placeholder
        putU32(12, serverId)
        putU32(16, dsuMessageData)

        // 80-byte payload (offset 20..99)
        buf[20] = min(gamepad.slot, 3)
        buf[21] = gamepad.connected ? 2 : 0
        buf[22] = 2 // Full Gyro
        buf[23] = 2 // Wireless
        for i in 0..<min(6, mac6Bytes.count) {
            buf[24 + i] = mac6Bytes[i]
        }
        buf[30] = gamepad.battery
        buf[31] = gamepad.connected ? 1 : 0
        putU32(32, packetNumber)

        buf[36] = gamepad.buttons1
        buf[37] = gamepad.buttons2
        buf[38] = gamepad.homeButton
        buf[39] = gamepad.touchButton
        buf[40] = gamepad.leftStickX
        buf[41] = gamepad.leftStickY
        buf[42] = gamepad.rightStickX
        buf[43] = gamepad.rightStickY
        buf[54] = gamepad.l2Analog
        buf[55] = gamepad.r2Analog

        putU64(68, timestampUs)
        putFloat(76, sample.axG)
        putFloat(80, sample.ayG)
        putFloat(84, sample.azG)
        putFloat(88, sample.gxDPS)
        putFloat(92, sample.gyDPS)
        putFloat(96, sample.gzDPS)

        putU32(8, ieeeCrc32(buf))
        return Data(buf)
    }

    private static func encodeJSON(_ obj: [String: Any]) -> String? {
        guard let data = try? JSONSerialization.data(withJSONObject: obj, options: [.sortedKeys]) else {
            return nil
        }
        return String(data: data, encoding: .utf8)
    }
}
