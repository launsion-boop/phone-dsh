// SPDX-License-Identifier: MIT
@preconcurrency import Citadel
import CryptoKit
#if canImport(Darwin)
import Darwin
#endif
import Foundation
import NIOSSH

/// Single authoritative source for SSH private key policy and upstream Citadel limits.
///
/// Upstream `Citadel` `0.12.0` (`OpenSSHKey.swift`: `rounds < 32` and
/// `CCitadelBcrypt/bcrypt-kdf.c`: `rounds >= 1`) accepts OpenSSH `bcrypt` KDF round
/// counts in `1...31` for encrypted Ed25519 and RSA private keys.
public enum SSHPrivateKeySupport {
    /// Maximum OpenSSH bcrypt KDF round count supported by upstream Citadel (`0.12.0`: `rounds < 32`).
    public static let maxSupportedBcryptRounds = 31

    /// Recommended bcrypt round count when re-encrypting a key within Citadel's limit.
    /// Each SSH command opens a new connection and reruns KDF, so keeping rounds modest
    /// (or storing an unencrypted key in iOS Keychain) avoids per-command latency.
    public static let recommendedBcryptRounds = 16

    /// Minimum accepted RSA modulus length in bits.
    public static let minimumRSABits = 2048
}

/// Structured errors thrown while inspecting, validating, or loading an SSH private key.
/// Never embeds passphrases or private key material in `errorDescription`.
public enum SSHPrivateKeyLoadError: LocalizedError, Equatable, Sendable {
    case emptyKey
    case invalidKeyFormat
    case multipleKeysUnsupported
    case unsupportedCipher(String)
    case unsupportedKDF(String)
    case unsupportedBcryptRounds(rounds: Int, maxSupported: Int)
    case unsupportedKeyType(String)
    case unsupportedEncryptedKeyType(String)
    case passphraseRequired
    case incorrectPassphrase
    case weakRSAKey(bits: Int, minimum: Int)
    case legacyRSADisabled

    public var errorDescription: String? {
        switch self {
        case .emptyKey:
            return "SSH private key is empty."
        case .invalidKeyFormat:
            return "Invalid SSH private key format. Supported keys: OpenSSH Ed25519, unencrypted ECDSA (OpenSSH or PEM P-256/P-384/P-521), and OpenSSH RSA (>= \(SSHPrivateKeySupport.minimumRSABits)-bit)."
        case .multipleKeysUnsupported:
            return "OpenSSH private key container must hold exactly one private key."
        case .unsupportedCipher(let cipher):
            return "Unsupported OpenSSH private key cipher '\(cipher)'. Supported ciphers: none, aes128-ctr, and aes256-ctr."
        case .unsupportedKDF(let kdf):
            return "Unsupported OpenSSH key derivation function '\(kdf)'. Supported KDFs: none or bcrypt (1–\(SSHPrivateKeySupport.maxSupportedBcryptRounds) rounds)."
        case .unsupportedBcryptRounds(let rounds, let maxSupported):
            let suggestedRounds = min(SSHPrivateKeySupport.recommendedBcryptRounds, maxSupported)
            return "Unsupported OpenSSH bcrypt rounds (\(rounds)); supported range is 1–\(maxSupported). Re-encrypt with: ssh-keygen -p -a \(suggestedRounds) -f <keyfile>"
        case .unsupportedKeyType(let keyType):
            return "Unsupported OpenSSH key type '\(keyType)'. Supported keys: Ed25519, ECDSA (P-256/P-384/P-521), and RSA (>= \(SSHPrivateKeySupport.minimumRSABits)-bit)."
        case .unsupportedEncryptedKeyType(let keyType):
            return "Encrypted '\(keyType)' private keys are not supported. Use an unencrypted ECDSA key or an Ed25519 key (1–\(SSHPrivateKeySupport.maxSupportedBcryptRounds) bcrypt rounds)."
        case .passphraseRequired:
            return "This SSH private key is encrypted and requires a passphrase."
        case .incorrectPassphrase:
            return "Incorrect passphrase for SSH private key."
        case .weakRSAKey(let bits, let minimum):
            return "RSA private key is \(bits) bits; at least \(minimum) bits is required. Prefer Ed25519 or ECDSA (P-256/P-384/P-521)."
        case .legacyRSADisabled:
            return "Legacy ssh-rsa (SHA-1) key authentication is disabled. Use an Ed25519 or ECDSA (P-256/P-384/P-521) key for OpenSSH 8.8+/9.x compatibility."
        }
    }
}

/// Uniquely-owned unmanaged mutable byte buffer wiped in place via `memset_s`.
///
/// Unlike Swift `Data` or `[UInt8]`, `SSHSecretBuffer` never participates in
/// Copy-on-Write sharing and never reallocates behind the caller's back, so
/// `wipe()` (and `deinit`) deterministically zeroes the exact heap bytes that
/// held passphrases and unencrypted raw key scalars.
final class SSHSecretBuffer {
    let count: Int
    private let storage: UnsafeMutableRawBufferPointer

    init(count: Int) {
        let actualCount = max(0, count)
        self.count = actualCount
        self.storage = UnsafeMutableRawBufferPointer.allocate(byteCount: max(actualCount, 1), alignment: 1)
        self.storage.initializeMemory(as: UInt8.self, repeating: 0)
    }

    convenience init(utf8 string: String) {
        let utf8 = string.utf8
        self.init(count: utf8.count)
        if count > 0, let base = storage.baseAddress?.assumingMemoryBound(to: UInt8.self) {
            var index = 0
            for byte in utf8 {
                base[index] = byte
                index += 1
            }
        }
    }

    deinit {
        wipe()
        storage.deallocate()
    }

    var rawBytes: UnsafeRawBufferPointer {
        UnsafeRawBufferPointer(rebasing: storage.prefix(count))
    }

    var mutableRawBytes: UnsafeMutableRawBufferPointer {
        UnsafeMutableRawBufferPointer(rebasing: storage.prefix(count))
    }

    func copyFrom(_ source: UnsafeRawBufferPointer, destinationOffset: Int = 0) {
        precondition(destinationOffset >= 0 && destinationOffset + source.count <= count)
        guard source.count > 0 else { return }
        let dest = UnsafeMutableRawBufferPointer(rebasing: storage[destinationOffset..<(destinationOffset + source.count)])
        dest.copyMemory(from: source)
    }

    func wipe() {
        Self.secureZero(mutableRawBytes)
    }

    @inline(never)
    static func secureZero(_ buffer: UnsafeMutableRawBufferPointer) {
        guard let base = buffer.baseAddress, buffer.count > 0 else { return }
        #if canImport(Darwin)
        _ = Darwin.memset_s(base, buffer.count, 0, buffer.count)
        #else
        let ptr = base.assumingMemoryBound(to: UInt8.self)
        for index in 0..<buffer.count {
            ptr[index] = 0
        }
        withExtendedLifetime(buffer) {}
        #endif
    }

    /// Creates a `Data` backed by dedicated unmanaged storage whose custom
    /// deallocator zeroes the buffer with `memset_s` before freeing it.
    func makeZeroingOnDeallocData() -> Data {
        guard count > 0 else { return Data() }
        let raw = UnsafeMutableRawPointer.allocate(byteCount: count, alignment: 1)
        if let src = storage.baseAddress {
            raw.copyMemory(from: src, byteCount: count)
        }
        return Data(
            bytesNoCopy: raw,
            count: count,
            deallocator: .custom { ptr, length in
                SSHSecretBuffer.secureZero(UnsafeMutableRawBufferPointer(start: ptr, count: length))
                ptr.deallocate()
            }
        )
    }
}

/// Parsed private key ready for SSH public-key authentication.
public enum SSHResolvedPrivateKey: Sendable {
    case ed25519(Curve25519.Signing.PrivateKey)
    case p256(P256.Signing.PrivateKey)
    case p384(P384.Signing.PrivateKey)
    case p521(P521.Signing.PrivateKey)
    case legacyRSA(Insecure.RSA.PrivateKey, bitLength: Int)

    public var algorithmName: String {
        switch self {
        case .ed25519: return "ssh-ed25519"
        case .p256: return "ecdsa-sha2-nistp256"
        case .p384: return "ecdsa-sha2-nistp384"
        case .p521: return "ecdsa-sha2-nistp521"
        case .legacyRSA: return "ssh-rsa"
        }
    }

    public var isModern: Bool {
        switch self {
        case .ed25519, .p256, .p384, .p521: return true
        case .legacyRSA: return false
        }
    }

    public func authenticationMethod(username: String) -> SSHAuthenticationMethod {
        switch self {
        case .ed25519(let key):
            return .ed25519(username: username, privateKey: key)
        case .p256(let key):
            return .p256(username: username, privateKey: key)
        case .p384(let key):
            return .p384(username: username, privateKey: key)
        case .p521(let key):
            return .p521(username: username, privateKey: key)
        case .legacyRSA(let key, _):
            return .rsa(username: username, privateKey: key)
        }
    }
}

/// Loads SSH private keys using upstream `Citadel` (OpenSSH Ed25519 & RSA, plain or encrypted
/// within `SSHPrivateKeySupport.maxSupportedBcryptRounds`) and `CryptoKit` (unencrypted ECDSA
/// P-256/P-384/P-521 in PEM or OpenSSH format), enforcing RSA modulus bit-length and legacy
/// SHA-1 opt-in policy.
public enum SSHPrivateKeyLoader {
    public static var minimumRSABitLength: Int { SSHPrivateKeySupport.minimumRSABits }
    public static var maxSupportedBcryptRounds: Int { SSHPrivateKeySupport.maxSupportedBcryptRounds }

    /// Loads and decrypts an SSH private key off the caller's actor (including `@MainActor`)
    /// so Citadel's `bcrypt_pbkdf` key derivation never blocks UI responsiveness.
    /// Propagates `CancellationError` untouched.
    public static func loadAsync(
        _ rawKey: String,
        passphrase: String = "",
        allowLegacyRSASHA1: Bool = true
    ) async throws -> SSHResolvedPrivateKey {
        try Task.checkCancellation()
        let task = Task.detached(priority: .userInitiated) {
            try Task.checkCancellation()
            return try Self.load(
                rawKey,
                passphrase: passphrase,
                allowLegacyRSASHA1: allowLegacyRSASHA1
            )
        }
        return try await withTaskCancellationHandler {
            let resolved = try await task.value
            try Task.checkCancellation()
            return resolved
        } onCancel: {
            task.cancel()
        }
    }

    public static func load(
        _ rawKey: String,
        passphrase: String = "",
        allowLegacyRSASHA1: Bool = true
    ) throws -> SSHResolvedPrivateKey {
        let normalized = rawKey
            .replacingOccurrences(of: "\r\n", with: "\n")
            .replacingOccurrences(of: "\r", with: "\n")
            .trimmingCharacters(in: .whitespacesAndNewlines)
        guard !normalized.isEmpty else {
            throw SSHPrivateKeyLoadError.emptyKey
        }

        // 1. Encrypted PEM private keys (PKCS#8 ENCRYPTED or legacy SEC1 Proc-Type: 4,ENCRYPTED).
        if normalized.hasPrefix(PEMArmor.begin("ENCRYPTED PRIVATE KEY")) {
            throw SSHPrivateKeyLoadError.unsupportedEncryptedKeyType("PEM")
        }

        // 2. Unencrypted PEM ECDSA keys (PKCS#8 `PRIVATE KEY` or SEC1 `EC PRIVATE KEY`) via CryptoKit.
        if normalized.hasPrefix(PEMArmor.begin("PRIVATE KEY")) ||
            normalized.hasPrefix(PEMArmor.begin("EC PRIVATE KEY")) {
            if normalized.contains("Proc-Type: 4,ENCRYPTED") {
                throw SSHPrivateKeyLoadError.unsupportedEncryptedKeyType("PEM")
            }
            if let key = try? P256.Signing.PrivateKey(pemRepresentation: normalized) {
                return .p256(key)
            }
            if let key = try? P384.Signing.PrivateKey(pemRepresentation: normalized) {
                return .p384(key)
            }
            if let key = try? P521.Signing.PrivateKey(pemRepresentation: normalized) {
                return .p521(key)
            }
            throw SSHPrivateKeyLoadError.invalidKeyFormat
        }

        // 3. OpenSSH private key container (`openssh-key-v1`): lightweight non-crypto header
        // inspection to produce accurate structured diagnostics before delegating decryption
        // and key parsing directly to upstream Citadel.
        let header = try OpenSSHKeyHeader.parse(normalized)

        switch header.publicKeyType {
        case "ssh-ed25519":
            let decryptionKey = try makeDecryptionKey(isEncrypted: header.isEncrypted, passphrase: passphrase)
            do {
                let key = try Curve25519.Signing.PrivateKey(
                    sshEd25519: header.canonicalOpenSSH,
                    decryptionKey: decryptionKey
                )
                return .ed25519(key)
            } catch {
                throw mapCitadelError(error, isEncrypted: header.isEncrypted)
            }

        case "ecdsa-sha2-nistp256", "ecdsa-sha2-nistp384", "ecdsa-sha2-nistp521":
            guard !header.isEncrypted else {
                throw SSHPrivateKeyLoadError.unsupportedEncryptedKeyType(header.publicKeyType)
            }
            return try decodeUnencryptedOpenSSHECDSA(header: header)

        case "ssh-rsa":
            let bitLength = try rsaModulusBitLength(fromOpenSSHPublicKeyBlob: header.publicKeyBlob)
            guard bitLength >= SSHPrivateKeySupport.minimumRSABits else {
                throw SSHPrivateKeyLoadError.weakRSAKey(bits: bitLength, minimum: SSHPrivateKeySupport.minimumRSABits)
            }
            guard allowLegacyRSASHA1 else {
                throw SSHPrivateKeyLoadError.legacyRSADisabled
            }
            let decryptionKey = try makeDecryptionKey(isEncrypted: header.isEncrypted, passphrase: passphrase)
            do {
                let key = try Insecure.RSA.PrivateKey(
                    sshRsa: header.canonicalOpenSSH,
                    decryptionKey: decryptionKey
                )
                return .legacyRSA(key, bitLength: bitLength)
            } catch {
                throw mapCitadelError(error, isEncrypted: header.isEncrypted)
            }

        default:
            throw SSHPrivateKeyLoadError.unsupportedKeyType(header.publicKeyType)
        }
    }

    /// Computes the exact RSA modulus bit-length from an SSH mpint byte array,
    /// stripping leading zero sign/padding bytes before counting from the MSB.
    public static func rsaModulusBitLength(fromMPInt bytes: [UInt8]) -> Int {
        bytes.withUnsafeBufferPointer { ptr in
            rsaModulusBitLength(fromMPInt: UnsafeRawBufferPointer(ptr))
        }
    }

    static func rsaModulusBitLength(fromMPInt bytes: UnsafeRawBufferPointer) -> Int {
        guard let firstNonZero = bytes.firstIndex(where: { $0 != 0 }) else {
            return 0
        }
        let leadingByte = bytes[firstNonZero]
        let leadingBits = 8 - Int(leadingByte.leadingZeroBitCount)
        return (bytes.count - firstNonZero - 1) * 8 + leadingBits
    }

    /// Extracts the RSA modulus from an SSH `ssh-rsa` public key blob and returns its exact bit-length.
    public static func rsaModulusBitLength(fromOpenSSHPublicKeyBlob blob: Data) throws -> Int {
        try blob.withUnsafeBytes { raw in
            var reader = SSHWireReader(buffer: raw)
            let keyType = try reader.readUTF8String()
            guard keyType == "ssh-rsa" else {
                throw SSHPrivateKeyLoadError.invalidKeyFormat
            }
            let exponent = try reader.readBytesSlice()
            let modulus = try reader.readBytesSlice()
            guard reader.isAtEnd, !exponent.isEmpty, !modulus.isEmpty else {
                throw SSHPrivateKeyLoadError.invalidKeyFormat
            }
            return rsaModulusBitLength(fromMPInt: modulus)
        }
    }

    private static func makeDecryptionKey(isEncrypted: Bool, passphrase: String) throws -> Data? {
        guard isEncrypted else { return nil }
        guard !passphrase.isEmpty else {
            throw SSHPrivateKeyLoadError.passphraseRequired
        }
        let buffer = SSHSecretBuffer(utf8: passphrase)
        defer { buffer.wipe() }
        return buffer.makeZeroingOnDeallocData()
    }

    private static func mapCitadelError(_ error: Error, isEncrypted: Bool) -> SSHPrivateKeyLoadError {
        if isEncrypted, error is InvalidOpenSSHKey {
            // Citadel throws `InvalidOpenSSHKey.invalidCheck` when the decrypted OpenSSH
            // checkint pair fails to match (the canonical wrong-passphrase signal).
            if String(describing: error).contains("invalidCheck") {
                return .incorrectPassphrase
            }
        }
        return .invalidKeyFormat
    }

    /// Parses an **unencrypted** (`cipher == "none"`, `kdf == "none"`) OpenSSH ECDSA private
    /// section into a `CryptoKit` signing key. Contains no cryptography — only OpenSSH wire
    /// field extraction handed directly to `CryptoKit`.
    private static func decodeUnencryptedOpenSSHECDSA(header: OpenSSHKeyHeader) throws -> SSHResolvedPrivateKey {
        let expectedCurve: String
        let coordinateLength: Int
        switch header.publicKeyType {
        case "ecdsa-sha2-nistp256":
            expectedCurve = "nistp256"
            coordinateLength = 32
        case "ecdsa-sha2-nistp384":
            expectedCurve = "nistp384"
            coordinateLength = 48
        case "ecdsa-sha2-nistp521":
            expectedCurve = "nistp521"
            coordinateLength = 66
        default:
            throw SSHPrivateKeyLoadError.unsupportedKeyType(header.publicKeyType)
        }

        // Validate outer public key blob matches curve & extract expected public point.
        let expectedPublicPoint: Data = try header.publicKeyBlob.withUnsafeBytes { raw in
            var pubReader = SSHWireReader(buffer: raw)
            let pubType = try pubReader.readUTF8String()
            let pubCurve = try pubReader.readUTF8String()
            let pubPoint = try pubReader.readBytesSlice()
            guard pubReader.isAtEnd, pubType == header.publicKeyType, pubCurve == expectedCurve, !pubPoint.isEmpty else {
                throw SSHPrivateKeyLoadError.invalidKeyFormat
            }
            return Data(pubPoint)
        }

        return try header.privateSection.withUnsafeBytes { raw in
            var reader = SSHWireReader(buffer: raw)
            let check0 = try reader.readUInt32()
            let check1 = try reader.readUInt32()
            guard check0 == check1 else {
                throw SSHPrivateKeyLoadError.invalidKeyFormat
            }
            let privateKeyType = try reader.readUTF8String()
            let curveName = try reader.readUTF8String()
            let publicPoint = try reader.readBytesSlice()
            let scalarMPInt = try reader.readBytesSlice()
            _ = try reader.readBytesSlice() // comment

            guard privateKeyType == header.publicKeyType,
                  curveName == expectedCurve,
                  Data(publicPoint) == expectedPublicPoint else {
                throw SSHPrivateKeyLoadError.invalidKeyFormat
            }

            // Verify OpenSSH sequential padding bytes (1, 2, ..., N) for blockSize 8.
            let padding = reader.remainingSlice()
            guard padding.count < 8 else {
                throw SSHPrivateKeyLoadError.invalidKeyFormat
            }
            for idx in 0..<padding.count {
                guard padding[idx] == UInt8(idx + 1) else {
                    throw SSHPrivateKeyLoadError.invalidKeyFormat
                }
            }

            // Convert SSH mpint scalar into fixed-width big-endian bytes in a zeroing buffer.
            let firstNonZero = scalarMPInt.firstIndex(where: { $0 != 0 }) ?? scalarMPInt.endIndex
            let trimmed = UnsafeRawBufferPointer(rebasing: scalarMPInt[firstNonZero...])
            guard !trimmed.isEmpty, trimmed.count <= coordinateLength else {
                throw SSHPrivateKeyLoadError.invalidKeyFormat
            }
            let scalarBuffer = SSHSecretBuffer(count: coordinateLength)
            defer { scalarBuffer.wipe() }
            scalarBuffer.copyFrom(trimmed, destinationOffset: coordinateLength - trimmed.count)
            let scalarData = scalarBuffer.makeZeroingOnDeallocData()

            switch header.publicKeyType {
            case "ecdsa-sha2-nistp256":
                guard let key = try? P256.Signing.PrivateKey(rawRepresentation: scalarData),
                      key.publicKey.x963Representation == expectedPublicPoint else {
                    throw SSHPrivateKeyLoadError.invalidKeyFormat
                }
                return .p256(key)
            case "ecdsa-sha2-nistp384":
                guard let key = try? P384.Signing.PrivateKey(rawRepresentation: scalarData),
                      key.publicKey.x963Representation == expectedPublicPoint else {
                    throw SSHPrivateKeyLoadError.invalidKeyFormat
                }
                return .p384(key)
            case "ecdsa-sha2-nistp521":
                guard let key = try? P521.Signing.PrivateKey(rawRepresentation: scalarData),
                      key.publicKey.x963Representation == expectedPublicPoint else {
                    throw SSHPrivateKeyLoadError.invalidKeyFormat
                }
                return .p521(key)
            default:
                throw SSHPrivateKeyLoadError.unsupportedKeyType(header.publicKeyType)
            }
        }
    }
}

// MARK: - Lightweight Non-Crypto OpenSSH Header Inspection

private enum PEMArmor {
    private static let dashes = String(repeating: "-", count: 5)
    static func begin(_ label: String) -> String { "\(dashes)BEGIN \(label)\(dashes)" }
    static func end(_ label: String) -> String { "\(dashes)END \(label)\(dashes)" }
}

private struct OpenSSHKeyHeader {
    let isEncrypted: Bool
    let publicKeyType: String
    let publicKeyBlob: Data
    let privateSection: Data
    let canonicalOpenSSH: String

    static func parse(_ normalized: String) throws -> OpenSSHKeyHeader {
        let beginLine = PEMArmor.begin("OPENSSH PRIVATE KEY")
        let endLine = PEMArmor.end("OPENSSH PRIVATE KEY")
        guard normalized.hasPrefix(beginLine), normalized.hasSuffix(endLine) else {
            throw SSHPrivateKeyLoadError.invalidKeyFormat
        }
        let body = normalized.dropFirst(beginLine.count).dropLast(endLine.count)
        let cleanedBase64 = String(body.filter { !$0.isWhitespace })
        guard !cleanedBase64.isEmpty,
              let container = Data(base64Encoded: cleanedBase64),
              !container.isEmpty else {
            throw SSHPrivateKeyLoadError.invalidKeyFormat
        }

        return try container.withUnsafeBytes { raw in
            var reader = SSHWireReader(buffer: raw)
            let magic = try reader.readSlice(count: 15)
            let expectedMagic = "openssh-key-v1\0"
            guard magic.elementsEqual(expectedMagic.utf8) else {
                throw SSHPrivateKeyLoadError.invalidKeyFormat
            }

            let cipherName = try reader.readUTF8String()
            let blockSize: Int
            switch cipherName {
            case "none":
                blockSize = 8
            case "aes128-ctr", "aes256-ctr":
                blockSize = 16
            default:
                throw SSHPrivateKeyLoadError.unsupportedCipher(cipherName)
            }

            let kdfName = try reader.readUTF8String()
            let kdfOptions = try reader.readBytesSlice()
            let isEncrypted: Bool
            switch kdfName {
            case "none":
                guard kdfOptions.isEmpty, cipherName == "none" else {
                    throw SSHPrivateKeyLoadError.invalidKeyFormat
                }
                isEncrypted = false
            case "bcrypt":
                guard cipherName != "none" else {
                    throw SSHPrivateKeyLoadError.invalidKeyFormat
                }
                var optReader = SSHWireReader(buffer: kdfOptions)
                let salt = try optReader.readBytesSlice()
                let rounds = try optReader.readUInt32()
                guard optReader.isAtEnd, !salt.isEmpty else {
                    throw SSHPrivateKeyLoadError.invalidKeyFormat
                }
                guard rounds >= 1, rounds <= UInt32(SSHPrivateKeySupport.maxSupportedBcryptRounds) else {
                    throw SSHPrivateKeyLoadError.unsupportedBcryptRounds(
                        rounds: Int(clamping: rounds),
                        maxSupported: SSHPrivateKeySupport.maxSupportedBcryptRounds
                    )
                }
                isEncrypted = true
            default:
                throw SSHPrivateKeyLoadError.unsupportedKDF(kdfName)
            }

            let keyCount = try reader.readUInt32()
            guard keyCount == 1 else {
                throw SSHPrivateKeyLoadError.multipleKeysUnsupported
            }
            let publicKeySlice = try reader.readBytesSlice()
            let privateSectionSlice = try reader.readBytesSlice()
            guard reader.isAtEnd,
                  privateSectionSlice.count >= blockSize,
                  privateSectionSlice.count % blockSize == 0 else {
                throw SSHPrivateKeyLoadError.invalidKeyFormat
            }

            var pubReader = SSHWireReader(buffer: publicKeySlice)
            let publicKeyType = try pubReader.readUTF8String()

            return OpenSSHKeyHeader(
                isEncrypted: isEncrypted,
                publicKeyType: publicKeyType,
                publicKeyBlob: Data(publicKeySlice),
                privateSection: Data(privateSectionSlice),
                canonicalOpenSSH: "\(beginLine)\n\(cleanedBase64)\n\(endLine)"
            )
        }
    }
}

private struct SSHWireReader {
    private let buffer: UnsafeRawBufferPointer
    private(set) var offset = 0

    init(buffer: UnsafeRawBufferPointer) {
        self.buffer = buffer
    }

    var isAtEnd: Bool { offset == buffer.count }

    func remainingSlice() -> UnsafeRawBufferPointer {
        UnsafeRawBufferPointer(rebasing: buffer[offset...])
    }

    mutating func readUInt32() throws -> UInt32 {
        guard buffer.count - offset >= 4 else {
            throw SSHPrivateKeyLoadError.invalidKeyFormat
        }
        let b0 = UInt32(buffer[offset])
        let b1 = UInt32(buffer[offset + 1])
        let b2 = UInt32(buffer[offset + 2])
        let b3 = UInt32(buffer[offset + 3])
        offset += 4
        return (b0 << 24) | (b1 << 16) | (b2 << 8) | b3
    }

    mutating func readSlice(count: Int) throws -> UnsafeRawBufferPointer {
        guard count >= 0, buffer.count - offset >= count else {
            throw SSHPrivateKeyLoadError.invalidKeyFormat
        }
        let slice = UnsafeRawBufferPointer(rebasing: buffer[offset..<(offset + count)])
        offset += count
        return slice
    }

    mutating func readBytesSlice() throws -> UnsafeRawBufferPointer {
        let length = Int(try readUInt32())
        return try readSlice(count: length)
    }

    mutating func readUTF8String() throws -> String {
        let slice = try readBytesSlice()
        guard let value = String(bytes: slice, encoding: .utf8) else {
            throw SSHPrivateKeyLoadError.invalidKeyFormat
        }
        return value
    }
}
