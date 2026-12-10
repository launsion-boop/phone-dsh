// SPDX-License-Identifier: MIT
import CryptoKit
import Foundation
import Security
import XCTest
@testable import PhoneDSHADB

final class TVADBInputChannelTests: XCTestCase {
    private func makeIdentity() throws -> ADBIdentity {
        let key = try XCTUnwrap(SecKeyCreateRandomKey([
            kSecAttrKeyType: kSecAttrKeyTypeRSA,
            kSecAttrKeySizeInBits: 2048,
        ] as CFDictionary, nil))
        return ADBIdentity(key: key)
    }

    private func makeShellFrame(_ kind: UInt8, _ payload: Data) -> Data {
        var data = Data([kind])
        data.appendLE(UInt32(payload.count))
        data.append(payload)
        return data
    }

    private func makeConnectedPacket() -> ADBPacket {
        ADBPacket(
            command: ADBPacket.connect,
            arg0: 0x01000000,
            arg1: 4096,
            payload: Data("device::ro.product.name=test;features=shell_v2,cmd;\0".utf8)
        )
    }

    func testEmbeddedDexIntegrityAndLineFormatters() {
        let dex = TVADBInputDaemon.dexBytes
        XCTAssertEqual(dex.count, TVADBInputDaemon.dexByteCount)
        XCTAssertEqual(dex.prefix(8), Data([0x64, 0x65, 0x78, 0x0A, 0x30, 0x33, 0x35, 0x00]))
        let digest = SHA256.hash(data: dex).map { String(format: "%02x", $0) }.joined()
        XCTAssertEqual(digest, TVADBInputDaemon.dexSha256)
        XCTAssertEqual(TVADBInputDaemon.dexSha256, "0f548a91d82bfcd0e20ed656628a7f93416ff5b4b386f8537307993b18740452")

        let sha8 = String(TVADBInputDaemon.dexSha256.prefix(8))
        XCTAssertEqual(TVADBInputDaemon.remoteDexPath, "/data/local/tmp/pdsh-input-daemon-\(sha8).dex")

        let launchCmd = TVADBInputDaemon.checkOrLaunchShellCommand
        XCTAssertTrue(launchCmd.contains(TVADBInputDaemon.remoteDexPath))
        XCTAssertTrue(launchCmd.contains("wc -c < \"$p\""))
        XCTAssertTrue(launchCmd.contains("\"\(TVADBInputDaemon.dexByteCount)\""))
        XCTAssertTrue(launchCmd.contains("sha256sum \"$p\""))
        XCTAssertTrue(launchCmd.contains("\"\(TVADBInputDaemon.dexSha256)\""))

        XCTAssertEqual(TVADBInputDaemon.formatKeyCommand(seq: 1, keyCode: 22), "k 1 22")
        XCTAssertEqual(TVADBInputDaemon.formatTapCommand(seq: 2, x: 960, y: 540), "t 2 960 540")
        XCTAssertEqual(TVADBInputDaemon.formatSwipeCommand(seq: 3, x1: 100, y1: 500, x2: 100, y2: 100, durationMs: 240), "s 3 100 500 100 100 240")
        XCTAssertEqual(TVADBInputDaemon.formatSwipeCommand(seq: 4, x1: 0, y1: 0, x2: 10, y2: 10, durationMs: 5), "s 4 0 0 10 10 40")
        XCTAssertEqual(TVADBInputDaemon.formatSwipeCommand(seq: 5, x1: 0, y1: 0, x2: 10, y2: 10, durationMs: 9999), "s 5 0 0 10 10 2000")
        XCTAssertEqual(TVADBInputDaemon.formatPingCommand(seq: 6), "p 6")
    }

    func testWarmSessionReusesSingleTransportForKeyTapAndSwipe() async throws {
        let endpoint = try ADBEndpoint(host: "192.168.1.50", port: 5555)
        let identity = try makeIdentity()
        let transport = ScriptedADB(packets: [
            makeConnectedPacket(),
            ADBPacket(command: ADBPacket.okay, arg0: 11, arg1: 1),
            ADBPacket(command: ADBPacket.write, arg0: 11, arg1: 1, payload: makeShellFrame(1, Data("@READY\n".utf8))),
            // Command 1: k 1 22
            ADBPacket(command: ADBPacket.okay, arg0: 11, arg1: 1),
            ADBPacket(command: ADBPacket.write, arg0: 11, arg1: 1, payload: makeShellFrame(1, Data("@1 OK\n".utf8))),
            // Command 2: t 2 960 540
            ADBPacket(command: ADBPacket.okay, arg0: 11, arg1: 1),
            ADBPacket(command: ADBPacket.write, arg0: 11, arg1: 1, payload: makeShellFrame(1, Data("@2 OK\n".utf8))),
            // Command 3: s 3 100 500 100 100 240
            ADBPacket(command: ADBPacket.okay, arg0: 11, arg1: 1),
            ADBPacket(command: ADBPacket.write, arg0: 11, arg1: 1, payload: makeShellFrame(1, Data("@3 OK\n".utf8))),
        ])

        final class Counter: @unchecked Sendable { var count = 0 }
        let opens = Counter()
        let channel = TVADBInputChannel(
            transportFactory: { _ in
                opens.count += 1
                return transport
            },
            identityProvider: { identity }
        )

        let ok1 = await channel.sendKey(endpoint: endpoint, keyCode: 22)
        let ok2 = await channel.sendTap(endpoint: endpoint, x: 960, y: 540)
        let ok3 = await channel.sendSwipe(endpoint: endpoint, x1: 100, y1: 500, x2: 100, y2: 100, durationMs: 240)
        let ready = await channel.isReady

        XCTAssertTrue(ok1)
        XCTAssertTrue(ok2)
        XCTAssertTrue(ok3)
        XCTAssertTrue(ready)
        XCTAssertEqual(opens.count, 1)

        await channel.close()
        XCTAssertTrue(transport.closed)
    }

    func testColdDeployUploadsDexAndStartsDaemonOnSameConnection() async throws {
        let endpoint = try ADBEndpoint(host: "192.168.1.50", port: 5555)
        let identity = try makeIdentity()
        // DEX is 6452 bytes -> chunks: 4091 + 2361 + EOF(0) = 3 WRTEs -> 3 OKAYs from adbd.
        let transport = ScriptedADB(packets: [
            makeConnectedPacket(),
            // Stream 1: checkOrLaunch -> @NEED_DEX + close
            ADBPacket(command: ADBPacket.okay, arg0: 21, arg1: 1),
            ADBPacket(command: ADBPacket.write, arg0: 21, arg1: 1, payload: makeShellFrame(1, Data("@NEED_DEX\n".utf8))),
            ADBPacket(command: ADBPacket.close, arg0: 21, arg1: 1),
            // Stream 2: uploadDex (3 chunks + exit 0 + close)
            ADBPacket(command: ADBPacket.okay, arg0: 22, arg1: 2),
            ADBPacket(command: ADBPacket.okay, arg0: 22, arg1: 2),
            ADBPacket(command: ADBPacket.okay, arg0: 22, arg1: 2),
            ADBPacket(command: ADBPacket.okay, arg0: 22, arg1: 2),
            ADBPacket(command: ADBPacket.write, arg0: 22, arg1: 2, payload: makeShellFrame(3, Data([0]))),
            ADBPacket(command: ADBPacket.close, arg0: 22, arg1: 2),
            // Stream 3: directLaunch -> @READY -> k 1 23 -> @1 OK
            ADBPacket(command: ADBPacket.okay, arg0: 23, arg1: 3),
            ADBPacket(command: ADBPacket.write, arg0: 23, arg1: 3, payload: makeShellFrame(1, Data("@READY\n".utf8))),
            ADBPacket(command: ADBPacket.okay, arg0: 23, arg1: 3),
            ADBPacket(command: ADBPacket.write, arg0: 23, arg1: 3, payload: makeShellFrame(1, Data("@1 OK\n".utf8))),
        ])

        let channel = TVADBInputChannel(
            transportFactory: { _ in transport },
            identityProvider: { identity }
        )

        let ok = await channel.sendKey(endpoint: endpoint, keyCode: 23)
        XCTAssertTrue(ok)
        await channel.close()
    }

    func testDaemonFailEntersBackoffAndReturnsFalse() async throws {
        let endpoint = try ADBEndpoint(host: "192.168.1.50", port: 5555)
        let identity = try makeIdentity()
        final class Counter: @unchecked Sendable { var count = 0 }
        let opens = Counter()
        let channel = TVADBInputChannel(
            transportFactory: { _ in
                opens.count += 1
                return ScriptedADB(packets: [
                    self.makeConnectedPacket(),
                    ADBPacket(command: ADBPacket.okay, arg0: 31, arg1: 1),
                    ADBPacket(command: ADBPacket.write, arg0: 31, arg1: 1, payload: self.makeShellFrame(1, Data("@FAIL blocked\n".utf8))),
                ])
            },
            identityProvider: { identity }
        )

        let first = await channel.sendKey(endpoint: endpoint, keyCode: 23)
        let second = await channel.sendKey(endpoint: endpoint, keyCode: 23)
        XCTAssertFalse(first)
        XCTAssertFalse(second)
        XCTAssertEqual(opens.count, 1, "second call during backoff must not reopen transport")
    }
}
