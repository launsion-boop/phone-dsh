// SPDX-License-Identifier: MIT
import XCTest
@testable import PhoneDSHADB

final class TVMotionProtocolTests: XCTestCase {
    func testPackBinaryFrameMatchesSpecLayoutAndEndianness() {
        let uuid = UUID(uuidString: "550E8400-E29B-41D4-A716-446655440000")!
        let sample = TVMotionProtocol.Sample(
            axG: 0.0,
            ayG: 1.0,
            azG: -0.5,
            gxDPS: 100.0,
            gyDPS: -250.0,
            gzDPS: 2000.0, // saturates at +32767
            timestampMs: 0x01020304,
            flags: []
        )

        let frame = TVMotionProtocol.packBinaryFrame(
            seq: 0x1234,
            sample: sample,
            buttonsMask: 0x01,
            deviceUUID: uuid
        )

        XCTAssertEqual(frame.count, 40)
        XCTAssertEqual(frame[0], 0x02)
        XCTAssertEqual(frame[1], 0x21)

        // seq = 0x1234 little-endian
        XCTAssertEqual(frame[2], 0x34)
        XCTAssertEqual(frame[3], 0x12)

        // timestamp_ms = 0x01020304 little-endian
        XCTAssertEqual(frame[4], 0x04)
        XCTAssertEqual(frame[5], 0x03)
        XCTAssertEqual(frame[6], 0x02)
        XCTAssertEqual(frame[7], 0x01)

        func readI16LE(_ offset: Int) -> Int16 {
            let lo = UInt16(frame[offset])
            let hi = UInt16(frame[offset + 1]) << 8
            return Int16(bitPattern: lo | hi)
        }

        XCTAssertEqual(readI16LE(8), 0)       // ax = 0g
        XCTAssertEqual(readI16LE(10), 8192)   // ay = +1.0g
        XCTAssertEqual(readI16LE(12), -4096)  // az = -0.5g
        XCTAssertEqual(readI16LE(14), 1638)   // gx = 100 * 16.384 = 1638.4 -> 1638
        XCTAssertEqual(readI16LE(16), -4096)  // gy = -250 * 16.384 = -4096
        XCTAssertEqual(readI16LE(18), 32767)  // gz saturates safely without wrap

        XCTAssertEqual(frame[20], 0x00) // flags
        XCTAssertEqual(frame[21], 0x01) // primary button bit
        XCTAssertEqual(frame[22], 0x00) // reserved
        XCTAssertEqual(frame[23], 0x00)

        // RFC 4122 big-endian UUID bytes at offsets 24..39
        let expectedUUIDBytes: [UInt8] = [
            0x55, 0x0E, 0x84, 0x00, 0xE2, 0x9B, 0x41, 0xD4,
            0xA7, 0x16, 0x44, 0x66, 0x55, 0x44, 0x00, 0x00,
        ]
        XCTAssertEqual(Array(frame[24..<40]), expectedUUIDBytes)
    }

    func testCoreMotionConversionNegatesAccelButNotGyro() {
        // iOS upright stationary gravity is (0, -1, 0) g; must map to phone_portrait (0, +1, 0) g.
        let sample = TVMotionProtocol.Sample.fromCoreMotion(
            gravityX: 0.0, gravityY: -1.0, gravityZ: 0.0,
            userAccelX: 0.1, userAccelY: -0.2, userAccelZ: 0.05,
            rotationRateXRadS: 0.0, rotationRateYRadS: 0.0, rotationRateZRadS: Double.pi,
            timestampSeconds: 12.345
        )
        XCTAssertEqual(sample.axG, -0.1, accuracy: 1e-6)
        XCTAssertEqual(sample.ayG, 1.2, accuracy: 1e-6)
        XCTAssertEqual(sample.azG, -0.05, accuracy: 1e-6)
        XCTAssertEqual(sample.gzDPS, 180.0, accuracy: 1e-4)
        XCTAssertEqual(sample.timestampMs, 12345)
    }

    func testDecodeServerMessages() {
        let welcome = TVMotionProtocol.decodeServerMessage(
            #"{"type":"welcome","protocol":1,"deviceId":"550e8400-e29b-41d4-a716-446655440000","assignedRole":"racket","sampleRateHz":100,"udpPort":47894}"#
        )
        XCTAssertEqual(
            welcome,
            .welcome(
                deviceID: "550E8400-E29B-41D4-A716-446655440000",
                assignedRole: .racket,
                sampleRateHz: 100,
                udpPort: 47894
            )
        )

        let roleCleared = TVMotionProtocol.decodeServerMessage(
            #"{"type":"role","role":null,"label":"TV Ready"}"#
        )
        XCTAssertEqual(roleCleared, .role(role: nil, label: "TV Ready"))

        let pong = TVMotionProtocol.decodeServerMessage(
            #"{"type":"pong","clientTime":12345,"serverTime":1733300000123}"#
        )
        XCTAssertEqual(pong, .pong(clientTimeMs: 12345, serverTimeMs: 1733300000123))
    }

    func testClampInt16HandlesNonFiniteAndSaturation() {
        XCTAssertEqual(TVMotionProtocol.clampInt16(.nan), 0)
        XCTAssertEqual(TVMotionProtocol.clampInt16(.infinity), 0)
        XCTAssertEqual(TVMotionProtocol.clampInt16(50000.0), Int16.max)
        XCTAssertEqual(TVMotionProtocol.clampInt16(-50000.0), Int16.min)
    }

    func testButtonsMaskUpdate() {
        var mask: UInt8 = 0
        mask = TVMotionProtocol.updateButtonsMask(mask, button: .primary, action: .down)
        XCTAssertEqual(mask, 0x01)
        mask = TVMotionProtocol.updateButtonsMask(mask, button: .secondary, action: .down)
        XCTAssertEqual(mask, 0x03)
        mask = TVMotionProtocol.updateButtonsMask(mask, button: .primary, action: .up)
        XCTAssertEqual(mask, 0x02)
    }

    func testPackDsuDataPacketMatchesReferenceGoldenVector() {
        var pad = TVMotionProtocol.DsuGamepadState(slot: 1)
        pad.setButton(.dpadUp, pressed: true)
        pad.setButton(.options, pressed: true)
        pad.setButton(.a, pressed: true)
        pad.setButton(.r2, pressed: true)
        pad.setButton(.home, pressed: true)

        let sample = TVMotionProtocol.Sample(
            axG: 0.25, ayG: -0.5, azG: 1.0,
            gxDPS: 12.5, gyDPS: -45.0, gzDPS: 180.0,
            timestampMs: 0
        )
        let packet = TVMotionProtocol.packDsuDataPacket(
            serverId: 0x1234_5678,
            packetNumber: 42,
            mac6Bytes: [0xAA, 0xBB, 0xCC, 0xDD, 0xEE, 0x01],
            gamepad: pad,
            sample: sample,
            timestampUs: 9_876_543_210
        )
        XCTAssertEqual(packet.count, TVMotionProtocol.dsuPacketLength)
        let hex = packet.map { String(format: "%02x", $0) }.joined()
        XCTAssertEqual(
            hex,
            "44535553e9035400ab831c19785634120200100001020202aabbccddee0105012a00000018220100808080800000000000000000000000ff000000000000000000000000ea16b04c020000000000803e000000bf0000803f00004841000034c200003443"
        )
    }
}
