// SPDX-License-Identifier: MIT
import CryptoKit
import Foundation
import NIO
@preconcurrency import NIOSSH
import Security
import XCTest
@testable import PhoneDSHSSH

final class SSHPrivateKeySupportTests: XCTestCase {
    // MARK: - Modern Key Parsing (Ed25519 + ECDSA P-256 / P-384 / P-521)

    func testLoadsPEMECDSAKeysForAllNISTCurves() throws {
        let p256 = P256.Signing.PrivateKey()
        let p384 = P384.Signing.PrivateKey()
        let p521 = P521.Signing.PrivateKey()

        let resolved256 = try SSHPrivateKeyLoader.load(p256.pemRepresentation)
        XCTAssertEqual(resolved256.algorithmName, "ecdsa-sha2-nistp256")
        XCTAssertTrue(resolved256.isModern)

        let resolved384 = try SSHPrivateKeyLoader.load(p384.pemRepresentation)
        XCTAssertEqual(resolved384.algorithmName, "ecdsa-sha2-nistp384")
        XCTAssertTrue(resolved384.isModern)

        let resolved521 = try SSHPrivateKeyLoader.load(p521.pemRepresentation)
        XCTAssertEqual(resolved521.algorithmName, "ecdsa-sha2-nistp521")
        XCTAssertTrue(resolved521.isModern)
    }

    func testLoadsOpenSSHPlainAndEncryptedECDSAAndEd25519KeysFromSSHKeygen() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("pdsh-ssh-keys-" + UUID().uuidString)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }

        let passphrase = "test-strong-passphrase-2026"
        let cases: [(type: String, bits: String?, expectedAlgorithm: String, encrypted: Bool)] = [
            ("ed25519", nil, "ssh-ed25519", false),
            ("ed25519", nil, "ssh-ed25519", true),
            ("ecdsa", "256", "ecdsa-sha2-nistp256", false),
            ("ecdsa", "256", "ecdsa-sha2-nistp256", true),
            ("ecdsa", "384", "ecdsa-sha2-nistp384", false),
            ("ecdsa", "384", "ecdsa-sha2-nistp384", true),
            ("ecdsa", "521", "ecdsa-sha2-nistp521", false),
            ("ecdsa", "521", "ecdsa-sha2-nistp521", true),
        ]

        for (index, item) in cases.enumerated() {
            let keyPath = dir.appendingPathComponent("id_\(index)")
            var args = ["-q", "-t", item.type, "-f", keyPath.path, "-N", item.encrypted ? passphrase : ""]
            if let bits = item.bits {
                args.append(contentsOf: ["-b", bits])
            }
            if item.encrypted {
                // Use 4 bcrypt rounds for fast deterministic tests while exercising real OpenSSH bcrypt_pbkdf + AES-256-CTR.
                args.append(contentsOf: ["-a", "4"])
            }
            try runSSHKeygen(args)

            let raw = try String(contentsOf: keyPath, encoding: .utf8)
            let loaded = try SSHPrivateKeyLoader.load(raw, passphrase: item.encrypted ? passphrase : "")
            XCTAssertEqual(loaded.algorithmName, item.expectedAlgorithm)
            XCTAssertTrue(loaded.isModern)

            if item.encrypted {
                // Wrong passphrase MUST fail cleanly without leaking the passphrase.
                XCTAssertThrowsError(try SSHPrivateKeyLoader.load(raw, passphrase: "wrong-secret-value")) { error in
                    XCTAssertFalse(error.localizedDescription.contains("wrong-secret-value"))
                    XCTAssertFalse(error.localizedDescription.contains(passphrase))
                }
                // Missing passphrase MUST fail.
                XCTAssertThrowsError(try SSHPrivateKeyLoader.load(raw, passphrase: ""))
            }
        }
    }

    func testRejectsExcessiveBcryptRounds() throws {
        // Synthetic OpenSSH header with bcrypt rounds = 65 (> maxBcryptRounds = 64).
        var payload = Data("openssh-key-v1\0".utf8)
        appendSSHString(Data("aes256-ctr".utf8), to: &payload)
        appendSSHString(Data("bcrypt".utf8), to: &payload)
        var kdfOpts = Data()
        appendSSHString(Data(repeating: 0x11, count: 16), to: &kdfOpts)
        appendUInt32(65, to: &kdfOpts)
        appendSSHString(kdfOpts, to: &payload)
        appendUInt32(1, to: &payload)
        var pub = Data()
        appendSSHString(Data("ecdsa-sha2-nistp256".utf8), to: &pub)
        appendSSHString(pub, to: &payload)
        appendSSHString(Data(repeating: 0, count: 32), to: &payload)

        let pem = "-----BEGIN OPENSSH PRIVATE KEY-----\n\(payload.base64EncodedString())\n-----END OPENSSH PRIVATE KEY-----\n"
        XCTAssertThrowsError(try SSHPrivateKeyLoader.load(pem, passphrase: "secret")) { error in
            XCTAssertTrue(error.localizedDescription.contains("rounds"))
            XCTAssertFalse(error.localizedDescription.contains("secret"))
        }
    }

    // MARK: - RSA Exact Bit-Length & Legacy SHA-1 Policy

    func testExactRSAModulusBitLengthStripsLeadingSignByte() {
        // 2048-bit modulus: 0x00 sign byte + 256 bytes with MSB set (0x80).
        let mod2048 = [UInt8(0x00), UInt8(0x80)] + [UInt8](repeating: 0x01, count: 255)
        XCTAssertEqual(SSHPrivateKeyLoader.rsaModulusBitLength(fromMPInt: mod2048), 2048)

        // 2040-bit modulus with leading 0x00 sign byte = 256 bytes total, MUST report 2040 (< 2048)!
        let mod2040 = [UInt8(0x00), UInt8(0xFF)] + [UInt8](repeating: 0x01, count: 254)
        XCTAssertEqual(SSHPrivateKeyLoader.rsaModulusBitLength(fromMPInt: mod2040), 2040)

        // 2047-bit modulus: 256 bytes starting with 0x7F (MSB clear).
        let mod2047 = [UInt8(0x7F)] + [UInt8](repeating: 0xFF, count: 255)
        XCTAssertEqual(SSHPrivateKeyLoader.rsaModulusBitLength(fromMPInt: mod2047), 2047)

        // All zero -> 0 bits.
        XCTAssertEqual(SSHPrivateKeyLoader.rsaModulusBitLength(fromMPInt: [0, 0, 0]), 0)
    }

    func testRejectsWeakRSAAndEnforcesAllowLegacyRSASHA1Flag() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("pdsh-ssh-rsa-" + UUID().uuidString)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }

        // 1024-bit weak RSA key MUST be rejected even when allowLegacyRSASHA1 == true.
        let weakPath = dir.appendingPathComponent("id_rsa_1024")
        try runSSHKeygen(["-q", "-t", "rsa", "-b", "1024", "-f", weakPath.path, "-N", ""])
        let weakRaw = try String(contentsOf: weakPath, encoding: .utf8)
        XCTAssertThrowsError(try SSHPrivateKeyLoader.load(weakRaw, allowLegacyRSASHA1: true)) { error in
            XCTAssertTrue(error.localizedDescription.contains("2048"), error.localizedDescription)
        }

        // 2048-bit RSA key: rejected when allowLegacyRSASHA1 == false, accepted as legacy when true.
        let rsa2048Path = dir.appendingPathComponent("id_rsa_2048")
        try runSSHKeygen(["-q", "-t", "rsa", "-b", "2048", "-f", rsa2048Path.path, "-N", ""])
        let rsa2048Raw = try String(contentsOf: rsa2048Path, encoding: .utf8)

        XCTAssertThrowsError(try SSHPrivateKeyLoader.load(rsa2048Raw, allowLegacyRSASHA1: false)) { error in
            XCTAssertTrue(error.localizedDescription.contains("disabled"), error.localizedDescription)
        }
        let legacy = try SSHPrivateKeyLoader.load(rsa2048Raw, allowLegacyRSASHA1: true)
        XCTAssertEqual(legacy.algorithmName, "ssh-rsa")
        XCTAssertFalse(legacy.isModern)
    }

    // MARK: - RFC 8332 RSA SHA-256 / SHA-512 Sign & Verify

    func testRFC8332RSASHA256AndSHA512SignVerify() throws {
        let attrs: [CFString: Any] = [
            kSecAttrKeyType: kSecAttrKeyTypeRSA,
            kSecAttrKeySizeInBits: 2048,
        ]
        var error: Unmanaged<CFError>?
        let privateKey = try XCTUnwrap(SecKeyCreateRandomKey(attrs as CFDictionary, &error))
        let publicKey = try XCTUnwrap(SecKeyCopyPublicKey(privateKey))
        let openSSHPub = try SSHRSAKeyVerifier.openSSHPublicKey(from: publicKey)
        XCTAssertTrue(openSSHPub.hasPrefix("ssh-rsa "))

        let payload = Data("phone-dsh-rfc8332-sign-verify-payload".utf8)
        for alg in SSHRSAAlgorithm.allCases {
            let sig = try SSHRSAKeyVerifier.sign(message: payload, privateKey: privateKey, algorithm: alg)
            XCTAssertEqual(sig.algorithm, alg)
            let wire = sig.encoded
            let decoded = try SSHRSAKeyVerifier.WireSignature.decode(wire)
            XCTAssertEqual(decoded, sig)

            XCTAssertTrue(try SSHRSAKeyVerifier.verify(wireSignature: wire, message: payload, openSSHPublicKey: openSSHPub))
            XCTAssertFalse(try SSHRSAKeyVerifier.verify(wireSignature: wire, message: Data("tampered".utf8), openSSHPublicKey: openSSHPub))

            var corruptedSig = sig.rawSignature
            corruptedSig[0] ^= 0xFF
            let badWire = SSHRSAKeyVerifier.WireSignature(algorithm: alg, rawSignature: corruptedSig).encoded
            XCTAssertFalse(try SSHRSAKeyVerifier.verify(wireSignature: badWire, message: payload, openSSHPublicKey: openSSHPub))
        }

        // Legacy ssh-rsa wire signature blob MUST be rejected by RFC 8332 WireSignature.decode.
        var sha1Wire = Data()
        appendSSHString(Data("ssh-rsa".utf8), to: &sha1Wire)
        appendSSHString(Data([1, 2, 3, 4]), to: &sha1Wire)
        XCTAssertThrowsError(try SSHRSAKeyVerifier.WireSignature.decode(sha1Wire))
    }

    // MARK: - Live In-Process NIOSSH Loopback Server Handshake (Zero XCTSkip)

    func testInProcessNIOSSHLoopbackAuthenticatesEd25519AndECDSAAndRefusesBadHostKey() async throws {
        let serverHostPriv = Curve25519.Signing.PrivateKey()
        let serverHostNIO = NIOSSHPrivateKey(ed25519Key: serverHostPriv)
        let serverHostPubString = String(openSSHPublicKey: serverHostNIO.publicKey)
        let wrongHostPubString = String(openSSHPublicKey: NIOSSHPrivateKey(ed25519Key: Curve25519.Signing.PrivateKey()).publicKey)

        let clientEd = Curve25519.Signing.PrivateKey()
        let clientP256 = P256.Signing.PrivateKey()
        let clientP384 = P384.Signing.PrivateKey()
        let clientP521 = P521.Signing.PrivateKey()

        let authorizedKeys: Set<NIOSSHPublicKey> = [
            NIOSSHPrivateKey(ed25519Key: clientEd).publicKey,
            NIOSSHPrivateKey(p256Key: clientP256).publicKey,
            NIOSSHPrivateKey(p384Key: clientP384).publicKey,
            NIOSSHPrivateKey(p521Key: clientP521).publicKey,
        ]

        let group = MultiThreadedEventLoopGroup(numberOfThreads: 1)
        let bootstrap = ServerBootstrap(group: group)
            .serverChannelOption(ChannelOptions.socketOption(.so_reuseaddr), value: 1)
            .childChannelInitializer { channel in
                let config = SSHServerConfiguration(
                    hostKeys: [serverHostNIO],
                    userAuthDelegate: StaticPublicKeyAuthDelegate(username: "tester", authorizedKeys: authorizedKeys),
                    globalRequestDelegate: nil
                )
                return channel.pipeline.addHandler(NIOSSHHandler(role: .server(config), allocator: channel.allocator, inboundChildChannelInitializer: nil))
            }

        let serverChannel = try await bootstrap.bind(host: "127.0.0.1", port: 0).get()
        let port = try XCTUnwrap(serverChannel.localAddress?.port)

        do {
            // Inspect host key must match exact Ed25519 server key.
            let observed = try await SSHConnection.inspectHostKey(host: "127.0.0.1", port: port)
            XCTAssertEqual(observed, serverHostPubString)

            // Authenticate with Ed25519 + ECDSA P-256 + P-384 + P-521 over live loopback NIOSSH!
            let keyStrings: [String] = [
                makeUnencryptedOpenSSHEd25519(clientEd),
                clientP256.pemRepresentation,
                clientP384.pemRepresentation,
                clientP521.pemRepresentation,
            ]

            for keyText in keyStrings {
                let conn = SSHConnection(
                    host: "127.0.0.1",
                    port: port,
                    username: "tester",
                    privateKey: keyText,
                    trustedHostKey: serverHostPubString,
                    allowLegacyRSASHA1: false
                )
                let client = try await conn.connect(timeout: 5)
                try await client.close()
            }

            // Changed host key MUST be refused.
            let badHostConn = SSHConnection(
                host: "127.0.0.1",
                port: port,
                username: "tester",
                privateKey: clientP256.pemRepresentation,
                trustedHostKey: wrongHostPubString,
                allowLegacyRSASHA1: false
            )
            do {
                let client = try await badHostConn.connect(timeout: 5)
                try? await client.close()
                XCTFail("Connection with mismatched trustedHostKey should have failed")
            } catch {
                // Expected refusal.
            }
        } catch {
            try? await serverChannel.close().get()
            try? await group.shutdownGracefully()
            throw error
        }
        try? await serverChannel.close().get()
        try? await group.shutdownGracefully()
    }

    // MARK: - Helpers

    private func runSSHKeygen(_ arguments: [String]) throws {
        let process = Process()
        process.executableURL = URL(fileURLWithPath: "/usr/bin/ssh-keygen")
        process.arguments = arguments
        let stderr = Pipe()
        process.standardOutput = Pipe()
        process.standardError = stderr
        try process.run()
        process.waitUntilExit()
        if process.terminationStatus != 0 {
            let errText = String(data: stderr.fileHandleForReading.readDataToEndOfFile(), encoding: .utf8) ?? ""
            XCTFail("ssh-keygen failed (\(process.terminationStatus)): \(errText)")
        }
    }

    private func makeUnencryptedOpenSSHEd25519(_ key: Curve25519.Signing.PrivateKey) -> String {
        var payload = Data("openssh-key-v1\0".utf8)
        appendSSHString(Data("none".utf8), to: &payload)
        appendSSHString(Data("none".utf8), to: &payload)
        appendSSHString(Data(), to: &payload)
        appendUInt32(1, to: &payload)

        var pubBlob = Data()
        appendSSHString(Data("ssh-ed25519".utf8), to: &pubBlob)
        appendSSHString(key.publicKey.rawRepresentation, to: &pubBlob)
        appendSSHString(pubBlob, to: &payload)

        var priv = Data()
        appendUInt32(0x11223344, to: &priv)
        appendUInt32(0x11223344, to: &priv)
        appendSSHString(Data("ssh-ed25519".utf8), to: &priv)
        appendSSHString(key.publicKey.rawRepresentation, to: &priv)
        appendSSHString(key.rawRepresentation + key.publicKey.rawRepresentation, to: &priv)
        appendSSHString(Data("test".utf8), to: &priv)
        let padLen = (8 - (priv.count % 8)) % 8
        for i in 0..<padLen {
            priv.append(UInt8(i + 1))
        }
        appendSSHString(priv, to: &payload)
        return "-----BEGIN OPENSSH PRIVATE KEY-----\n\(payload.base64EncodedString())\n-----END OPENSSH PRIVATE KEY-----\n"
    }

    private func appendUInt32(_ value: UInt32, to data: inout Data) {
        var be = value.bigEndian
        withUnsafeBytes(of: &be) { data.append(contentsOf: $0) }
    }

    private func appendSSHString(_ value: Data, to data: inout Data) {
        appendUInt32(UInt32(value.count), to: &data)
        data.append(value)
    }
}

private final class StaticPublicKeyAuthDelegate: NIOSSHServerUserAuthenticationDelegate {
    let supportedAuthenticationMethods: NIOSSHAvailableUserAuthenticationMethods = [.publicKey]
    private let username: String
    private let authorizedKeys: Set<NIOSSHPublicKey>

    init(username: String, authorizedKeys: Set<NIOSSHPublicKey>) {
        self.username = username
        self.authorizedKeys = authorizedKeys
    }

    func requestReceived(
        request: NIOSSHUserAuthenticationRequest,
        responsePromise: EventLoopPromise<NIOSSHUserAuthenticationOutcome>
    ) {
        guard request.username == username,
              case .publicKey(let offer) = request.request,
              authorizedKeys.contains(offer.publicKey) else {
            responsePromise.succeed(.failure)
            return
        }
        responsePromise.succeed(.success)
    }
}
